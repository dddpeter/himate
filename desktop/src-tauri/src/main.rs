// HiMate 桌面壳（PLAN-DESKTOP）：Spring Boot 后端作为 sidecar。
// 壳负责：选空闲端口 → 拉起 JVM → 轮询 /runtime/ready → 导航主窗口；
// 窗口加载的是后端伺服的 UI（同源）。「页面零改动」原则下仅开一个 IPC 例外：
// 预览面板「另存为」命令 save_file_as（capabilities/remote 放行给 127.0.0.1 端口段）。
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use std::io::{Read, Write};
use std::net::TcpListener;
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::Mutex;
use std::time::{Duration, Instant};

use tauri::tray::{MouseButton, MouseButtonState, TrayIconEvent};
use tauri::{AppHandle, Manager, RunEvent, WebviewUrl, WebviewWindowBuilder, WindowEvent};
use tauri_plugin_notification::NotificationExt;

mod orphan;

/// 共享 sidecar 句柄：退出事件统一回收。
struct Backend(Mutex<Option<Child>>);

/// 桌面端固定监听端口：外部集成（A2A 协作 / metric 采集）需要可预期的端点，
/// 随机端口对它们不可用。占用冲突时从本端口起向上顺延探测（18089+N），
/// 仍落在可预期的小范围内。绑定范围（仅本机/局域网）由后端「设置 → 运行环境」管理。
const FIXED_PORT: u16 = 18089;

/// 端口顺延探测次数：18089–18098；段内全占则启动失败（弹系统通知）。
const PORT_PROBE_ATTEMPTS: u16 = 10;

fn main() {
    // WebKitGTK 创建 webview 时读这些开关；必须早于 .build() 创建窗口。
    // main 开头单线程，set_var 无竞争；内置后 desktop 文件里的 env 前缀可删。
    // 硬件加速定案（2026-12-26）：保持开启、不设用户开关、不可用时自动降级。
    // - Windows（WebView2）/ macOS（WKWebView）无需设参：默认即硬件加速，
    //   GPU 故障时引擎自动回退软件渲染。
    // - Linux（WebKitGTK）：
    //   · 有可用 DRM 渲染节点 → FORCE_COMPOSITING_MODE=1（GPU 合成 + DMABUF 零拷贝，
    //     2026-12-21 AMD 独显实测无黑屏；切勿再设 DISABLE_DMABUF_RENDERER——它会绕开
    //     零拷贝路径，表现为 GPU busy 常态 0%、WebKitWebProcess CPU 常驻 26%）；
    //   · 无可用渲染节点（纯软 VM/无 GPU/无 video 组权限）→ 显式
    //     DISABLE_COMPOSITING_MODE=1 降级软件渲染：FORCE=1 是"强制开"，GPU 不可用
    //     时无定义行为（黑屏），必须切到显式降级分支。两变量互斥，同设行为未定义。
    #[cfg(target_os = "linux")]
    {
        let gpu_ok = linux_render_node_available();
        if gpu_ok {
            // 先清对面：用户可能在 shell/profile 里手工设过 DISABLE 兜底，
            // 两变量同设行为未定义（见上），必须互斥保证只留一支。
            std::env::remove_var("WEBKIT_DISABLE_COMPOSITING_MODE");
            std::env::set_var("WEBKIT_FORCE_COMPOSITING_MODE", "1");
        } else {
            std::env::remove_var("WEBKIT_FORCE_COMPOSITING_MODE");
            std::env::set_var("WEBKIT_DISABLE_COMPOSITING_MODE", "1");
        }
        // 分支选择落日志：黑屏排查第一步就是确认走的哪支
        log_line(&format!(
            "[desktop] 硬件加速: {}（renderD 探测={}）",
            if gpu_ok { "开(FORCE_COMPOSITING)" } else { "降级(DISABLE_COMPOSITING)" },
            gpu_ok
        ));
    }
    // 开机自启项带 --minimized：静默启动驻留托盘（后端就绪后不 show，见 launch_backend）
    let minimized = std::env::args().any(|a| a == "--minimized");
    tauri::Builder::default()
        // 单实例必须最先注册：二次启动聚焦已有窗口后自动退出
        .plugin(tauri_plugin_single_instance::init(|app, _argv, _cwd| {
            log_line("[desktop] single-instance callback fired");
            show_main_window(app);
        }))
        .plugin(tauri_plugin_notification::init())
        .manage(Backend(Mutex::new(None)))
        // 页面经 window.__TAURI__.core.invoke 调用的命令（壳对页面的唯一暴露面）
        .invoke_handler(tauri::generate_handler![save_file_as, open_external])
        .setup(move |app| {
            setup_tray(app.handle())?;
            let handle = app.handle().clone();
            // 后端启动放独立线程，不阻塞 Tauri 主线程；就绪后再导航主窗口
            std::thread::spawn(move || {
                if let Err(e) = launch_backend(&handle, minimized) {
                    log_line(&format!("[desktop] 启动失败: {e}"));
                    // 壳启动失败（如端口段耗尽）必须可感知：只写日志用户就是双击无响应
                    let _ = handle
                        .notification()
                        .builder()
                        .title("HiMate")
                        .body(format!("启动失败：{e}"))
                        .show();
                }
            });
            Ok(())
        })
        .build(tauri::generate_context!())
        .expect("Tauri 应用构建失败")
        .run(|app, event| {
            if let RunEvent::Exit = event {
                reap_backend(app, "应用退出");
            }
        });
}
// ==================== 页面 IPC 命令（唯一暴露面，capabilities/remote 放行） ====================

/// 外链打开：聊天气泡/预览里的 http(s)/mailto 链接经系统默认应用打开——webview 拦
/// window.open/target=_blank 新窗口，原生 <a> 点击无响应。协议白名单把守，其余拒绝
/// （不让页面借 IPC 开 file:// 或任意自定义 scheme）。mailto:// 双斜杠是模型常见笔误，
/// 规范化为 mailto:，否则邮件客户端把 // 当域名的一部分。
#[tauri::command]
async fn open_external(url: String) -> Result<(), String> {
    let trimmed = url.trim();
    let lower = trimmed.to_ascii_lowercase();
    if !(lower.starts_with("http://")
        || lower.starts_with("https://")
        || lower.starts_with("mailto:"))
    {
        return Err(format!("不支持的链接协议: {trimmed}"));
    }
    let normalized = if lower.starts_with("mailto://") {
        format!("mailto:{}", &trimmed["mailto://".len()..])
    } else {
        trimmed.to_string()
    };
    open::that(&normalized).map_err(|e| format!("打开链接失败: {e}"))
}

/// 预览面板「另存为」：弹系统保存对话框，把页面带来的文件字节写入选定路径。
/// 页面在桌面壳里与后端同源，自己 fetch 预览端点时带鉴权头，所以壳只管挑路径 + 写盘，
/// 不为下载另开免鉴权端点。返回 Ok(None) = 用户取消；Some = 实际写入路径（页面可提示）。
#[tauri::command]
async fn save_file_as(file_base64: String, file_name: String) -> Result<Option<String>, String> {
    use base64::Engine as _;
    let bytes = base64::engine::general_purpose::STANDARD
        .decode(file_base64.as_bytes())
        .map_err(|e| format!("文件数据解码失败: {e}"))?;
    if bytes.is_empty() {
        return Err("文件内容为空".into());
    }
    // 文件名只做对话框默认建议：剥掉平台非法字符，别让一个怪名字把保存搞挂
    let suggested: String = file_name
        .chars()
        .map(|c| {
            if matches!(c, '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|') {
                '_'
            } else {
                c
            }
        })
        .collect();
    let suggested = suggested.trim();
    let suggested = if suggested.is_empty() { "file" } else { suggested };
    // GTK 对话框必须回主线程：AsyncFileDialog 自带线程编排，tokio worker 里 await 安全
    let picked = rfd::AsyncFileDialog::new()
        .set_file_name(suggested)
        .save_file()
        .await;
    let Some(handle) = picked else {
        log_line("[desktop] 另存为：用户取消");
        return Ok(None);
    };
    let target = handle.path();
    std::fs::write(target, &bytes).map_err(|e| format!("写入 {} 失败: {e}", target.display()))?;
    log_line(&format!(
        "[desktop] 另存为完成: {}（{} 字节）",
        target.display(),
        bytes.len()
    ));
    Ok(Some(target.display().to_string()))
}

/// 显示并置前主窗口：托盘单击、托盘菜单、单实例二次启动共用。
fn show_main_window(app: &AppHandle) {
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.unminimize();
        let shown = w.show();
        let _ = w.set_focus();
        log_line(&format!("[desktop] show_main_window: show={shown:?}"));
    } else {
        log_line("[desktop] show_main_window: main window NOT FOUND");
    }
}

/// 首次隐藏到托盘时弹一条系统通知（Windows 惯例，仅一次）；sentinel 落 ~/.himate。
fn notify_tray_hint_once(app: &AppHandle) {
    let Some(home) = std::env::var_os("USERPROFILE")
        .filter(|v| !v.is_empty())
        .or_else(|| std::env::var_os("HOME").filter(|v| !v.is_empty()))
    else {
        return;
    };
    let sentinel = PathBuf::from(home).join(".himate").join(".tray-hint-shown");
    if sentinel.exists() {
        return;
    }
    let shown = app
        .notification()
        .builder()
        .title("HiMate")
        .body("已最小化到系统托盘，后台继续运行；点托盘图标可回到窗口")
        .show()
        .is_ok();
    // 无论通知是否成功都落 sentinel：去重优先，通知失败也不反复骚扰
    if std::fs::write(&sentinel, b"1").is_ok() {
        log_line(&format!("[desktop] 首次托盘提示已处理（发送成功={shown}）"));
    }
}

/// 托盘：左键单击恢复窗口 / 右键菜单（显示主窗口 / 退出）。
fn setup_tray(app: &AppHandle) -> tauri::Result<()> {
    use tauri::menu::{MenuBuilder, MenuItem};
    let show = MenuItem::with_id(app, "show", "显示 HiMate", true, None::<&str>)?;
    let quit = MenuItem::with_id(app, "quit", "退出 HiMate", true, None::<&str>)?;
    let menu = MenuBuilder::new(app).item(&show).separator().item(&quit).build()?;
    let mut builder = tauri::tray::TrayIconBuilder::with_id("main-tray")
        .tooltip("HiMate")
        .menu(&menu)
        // 注意：tauri 2.2 曾把此方法改名为 menu_on_left_click，后续版本又弃用新名
        // 回归本名；以实际依赖版本编译警告为准
        .show_menu_on_left_click(false)
        .on_menu_event(|app, event| match event.id().as_ref() {
            "show" => show_main_window(app),
            "quit" => app.exit(0),
            _ => {}
        })
        .on_tray_icon_event(|tray, event| {
            // 左键单击/双击都恢复窗口（点 X 隐藏后的回头路；双击时单击已先亮窗，再亮一次幂等）；
            // 右键仍弹菜单
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            }
            | TrayIconEvent::DoubleClick {
                button: MouseButton::Left,
                ..
            } = event
            {
                show_main_window(tray.app_handle());
            }
        });
    if let Some(icon) = app.default_window_icon() {
        builder = builder.icon(icon.clone());
    }
    builder.build(app)?;
    Ok(())
}

/// 选空闲端口 → 拉起后端 → 轮询就绪 → 导航主窗口。
/// minimized（--minimized，开机自启）：就绪后不亮窗，驻留托盘；失败分支仍亮窗。
fn launch_backend(app: &AppHandle, minimized: bool) -> Result<(), String> {
    if minimized {
        log_line("[desktop] minimized start: 后端就绪前窗口保持隐藏，就绪后驻留托盘");
    }
    let (java, jar) = locate_backend(app)?;
    // 清历史孤儿必须先于选端口：孤儿还占着 18089 起的端口，先清理才能拿回首选端口。
    // 壳异常退出（SIGHUP/崩溃/双开竞态）时 RunEvent::Exit 不触发，reap_backend 没机会
    // 跑，留下的 JVM 会一直占端口——攒几个就端口段耗尽。
    reap_stale_orphans();
    let port = pick_port()?;

    // sidecar 输出落到与后端同一日志目录，排查问题一个地方看全
    let mut child = spawn_sidecar(&java, &jar, port)?;

    // spawn 成功就立刻交给统一回收：启动窗口期内壳被关掉也能杀掉 sidecar，
    // 不会留孤儿 JVM 占端口和内存（run 的 Exit 事件按 state 兜底）
    *app.state::<Backend>().0.lock().unwrap() = Some(child);

    // 先建隐藏窗口加载本地兜底页，就绪后再导航，避免白屏/连接拒绝闪现
    let window = match WebviewWindowBuilder::new(app, "main", WebviewUrl::App("index.html".into()))
        .title("HiMate")
        .inner_size(1280.0, 840.0)
        .min_inner_size(960.0, 640.0)
        .visible(false)
        .build()
    {
        Ok(w) => {
            // 点 X/Alt+F4 不退出：拦截关闭请求转隐藏到托盘，后端继续在后台跑；
            // 真正退出走托盘菜单（app.exit → RunEvent::Exit → reap_backend）
            let app_for_close = app.clone();
            w.on_window_event(move |event| {
                if let WindowEvent::CloseRequested { api, .. } = event {
                    api.prevent_close();
                    if let Some(w) = app_for_close.get_webview_window("main") {
                        let _ = w.hide();
                        log_line("[desktop] X close: prevent_close + hide done");
                    }
                    // 首次提示的 WinRT toast 初始化会干扰主循环数秒，把 hide 拖到
                    // 5 秒后才落地（真机实测）——延后 3 秒再发，点 X 立即消失
                    let app = app_for_close.clone();
                    std::thread::spawn(move || {
                        std::thread::sleep(std::time::Duration::from_millis(3000));
                        notify_tray_hint_once(&app);
                    });
                }
            });
            w
        }
        Err(e) => {
            reap_backend(app, "创建主窗口失败");
            return Err(format!("创建主窗口失败: {e}"));
        }
    };

    // 就绪等待：后端「启动即退」时自动重试一次——安装后首次运行常被杀软对刚解包
    // 文件的全量扫描/占用打断（本机实测：首次报 CNFE JarLauncher，重跑即好），
    // 别让用户第一次启动就吃错误页；重试仍死才走错误分支
    let mut attempt = 1;
    let outcome = loop {
        let o = wait_backend_ready(app, port, Duration::from_secs(120));
        match o {
            BackendStart::Died(_code) if attempt == 1 => {
                attempt += 1;
                reap_backend(app, "后端启动即退，自动重试（可能是杀软扫描/文件占用）");
                std::thread::sleep(Duration::from_secs(2));
                child = spawn_sidecar(&java, &jar, port)?;
                *app.state::<Backend>().0.lock().unwrap() = Some(child);
            }
            _ => break o,
        }
    };

    match outcome {
        BackendStart::Ready => {
            // 每次启动带时间戳 query 作 cache-buster：URL 变了 WebView2 缓存键就变，
            // 升级装完重启必拉新入口页——连老版本缓存的「无 Cache-Control 旧条目」也能绕开
            // （服务端已配 no-cache 兜底，这里是双保险；服务端对带 query 的 / 同样回 index.html）
            let bust = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_millis())
                .unwrap_or(0);
            let url: tauri::Url = format!("http://127.0.0.1:{port}/?t={bust}")
                .parse()
                .map_err(|e| format!("URL 解析失败: {e}"))?;
            if let Err(e) = window.navigate(url) {
                reap_backend(app, "导航失败");
                // 别把用户晾在看不见的隐藏窗口里：给出错误文案再亮窗
                let _ = window.eval(
                    "document.body.classList.add('is-error');document.querySelector('.status').textContent = '主窗口加载失败，请查看 ~/.himate/logs/ 下的日志';",
                );
                let _ = window.show();
                return Err(format!("导航失败: {e}"));
            }
            if minimized {
                // 静默启动：窗口保持隐藏驻留托盘；托盘左键单击 / 二次启动 exe 唤窗
                log_line("[desktop] minimized start: ready，窗口驻留托盘");
            } else {
                let _ = window.show();
                let _ = window.set_focus();
            }
            Ok(())
        }
        BackendStart::Died(code) => {
            let detail = code
                .map(|c| format!("（退出码 {c}）"))
                .unwrap_or_else(|| "（进程被终止）".to_string());
            let msg = format!("后端启动失败{detail}，请查看 ~/.himate/logs/ 下的日志");
            let _ = window.eval(format!(
                "document.body.classList.add('is-error');document.querySelector('.status').textContent = '{msg}';"
            ));
            let _ = window.show();
            reap_backend(app, "后端进程提前退出");
            Err(format!("后端提前退出（端口 {port}）{detail}"))
        }
        BackendStart::TimedOut => {
            reap_backend(app, "后端 120 秒未就绪");
            let _ = window.eval(
                "document.body.classList.add('is-error');document.querySelector('.status').textContent = '后端 120 秒内未就绪，请查看 ~/.himate/logs/ 下的日志';",
            );
            let _ = window.show();
            Err(format!("后端未就绪（端口 {port}）"))
        }
    }
}

/// Linux 探测：是否存在当前用户可打开的 DRM 渲染节点（/dev/dri/renderD*）。
/// 直接试 open 判定：节点缺失（纯软 VM/无 GPU）或无 video 组权限时
/// 返回 false，调用方据此切到 DISABLE 分支。open 成功后立即 drop，
/// 不留 fd。注意不能靠 stat 的 mode 位判断——renderD* 是 root 属主
/// 0660，属主读位恒置 1，与"当前用户能否打开"无关。
#[cfg(target_os = "linux")]
fn linux_render_node_available() -> bool {
    let dir = match std::fs::read_dir("/dev/dri") {
        Ok(d) => d,
        Err(_) => return false, // 目录不存在 = 无 DRM 设备
    };
    for entry in dir.flatten() {
        let name = entry.file_name();
        if name.to_string_lossy().starts_with("renderD") {
            let path = entry.path();
            let fd = match std::fs::OpenOptions::new().read(true).open(&path) {
                Ok(f) => f,
                Err(_) => continue, // 打不开（无权限）试下一个
            };
            drop(fd);
            return true;
        }
    }
    false
}

/// tauri 的 resource_dir 在 Windows 返回 verbatim 路径（\\?\C:\...）：
/// CreateProcess 能用它启动 java，但 java 启动器的 -jar 对 verbatim 路径
/// 读得出清单却加载不了类条目（CNFE JarLauncher，本机实测），统一剥掉前缀。
/// UNC 形态（\\?\UNC\server\share）还原为 \\server\share。
fn plain_path(p: PathBuf) -> PathBuf {
    let s = p.as_os_str().to_string_lossy();
    if let Some(rest) = s.strip_prefix(r"\\?\UNC\") {
        return PathBuf::from(format!(r"\\{rest}"));
    }
    match s.strip_prefix(r"\\?\") {
        Some(rest) => PathBuf::from(rest.to_string()),
        None => p,
    }
}

/// 后端定位：env 显式覆盖（本机 dev）→ 打包资源（jlink 运行时 + jar）。
fn locate_backend(app: &AppHandle) -> Result<(PathBuf, PathBuf), String> {
    if let (Ok(java), Ok(jar)) = (
        std::env::var("HIMATE_DESKTOP_JAVA"),
        std::env::var("HIMATE_DESKTOP_JAR"),
    ) {
        return Ok((PathBuf::from(java), PathBuf::from(jar)));
    }
    let res = plain_path(
        app.path()
            .resource_dir()
            .map_err(|e| format!("解析资源目录失败: {e}"))?,
    );
    // 注意布局语义：bundle.resources 用显式路径（非 glob）时保留完整相对路径，
    // 产物落在 <resource_dir>/resources/...（tauri-cli 2.13 实测；glob 形式会丢目录条目，
    // 见 docs/reviews/2026-12-05-desktop-adversarial-review.md F9）
    let java = if cfg!(windows) {
        res.join("resources/runtime/bin/java.exe")
    } else {
        res.join("resources/runtime/bin/java")
    };
    let jar = res.join("resources/himate-app.jar");
    if !java.is_file() {
        return Err(format!("缺少内置 JRE: {}", java.display()));
    }
    if !jar.is_file() {
        return Err(format!("缺少后端 jar: {}", jar.display()));
    }
    Ok((java, jar))
}

/// CDS 应用归档（jar 同目录 himate.jsa，构建期训练生成）。存在则自动启用
/// （缺省 -Xshare:auto：归档与 JVM/jar 不匹配时静默回退普通加载，不会启动失败）。
fn locate_cds_archive(jar: &PathBuf) -> Option<PathBuf> {
    let jsa = jar.with_extension("jsa");
    jsa.is_file().then_some(jsa)
}

/// 组装并拉起 sidecar：读 desktop.env 可选配置 → 开日志句柄 → spawn。
/// 重试逻辑会再次调用本函数，日志句柄与配置每次重新取。
fn spawn_sidecar(java: &PathBuf, jar: &PathBuf, port: u16) -> Result<Child, String> {
    // 安装目录可选配置（对位 jar+bat 版的 config.bat）：desktop.env 放 jar 旁
    let jar_dir = jar.parent().unwrap_or(std::path::Path::new(".")).to_path_buf();
    let (env_overrides, extra_args) = load_desktop_env(&jar_dir);
    // CDS 应用归档随 jar 分发（构建期训练生成 himate.jsa），存在则提前注入（置于 -jar 前，
    // 先于 desktop.env 的 JAVA_ARGS，用户同名参数可覆盖）
    let mut extra_args = extra_args;
    // 减少启动期 /tmp 写入（hsperfdata），对 jlink 精简运行时零风险小收益；
    // 用户在 desktop.env 的 JAVA_ARGS 里已显式指定同名参数时不重复注入
    if !extra_args.iter().any(|a| a.starts_with("-XX:+PerfDisableSharedMem")) {
        extra_args.push("-XX:+PerfDisableSharedMem".into());
    }
    if let Some(jsa) = locate_cds_archive(jar) {
        log_line(&format!("[desktop] 启用 CDS 归档: {}", jsa.display()));
        extra_args.push("-XX:SharedArchiveFile".into());
        extra_args.push(jsa.display().to_string());
    }
    if !env_overrides.is_empty() || !extra_args.is_empty() {
        log_line(&format!(
            "[desktop] 应用 desktop.env：{} 项环境配置 / {} 个 JVM 参数",
            env_overrides.len(),
            extra_args.len()
        ));
    }
    let log_out = sidecar_log_file()?;
    let log_err = log_out
        .try_clone()
        .map_err(|e| format!("复制日志句柄失败: {e}"))?;
    spawn_backend(
        java,
        jar,
        port,
        &env_overrides,
        &extra_args,
        Stdio::from(log_out),
        Stdio::from(log_err),
    )
    .map_err(|e| format!("启动后端失败 java={}: {e}", java.display()))
}

/// 安装目录可选配置文件 resources/desktop.env（与 jar 同目录）：
/// - `KEY=VALUE` → 注入 sidecar 环境变量（Spring relaxed binding：HIMATE_DB_PATH→
///   himate.db.path、STORAGE_LOCALPATH→storage.local-path、HIMATE_MEMORYDIR→
///   himate.memory-dir、HIMATE_LOGDIR→himate.log.dir）
/// - `JAVA_ARGS=...` → 追加 JVM 参数（置于 -jar 之前，如 -Xms256m -Xmx1024m）
/// - `#` 开头为整行注释；`#` 前有空白（空格/制表符/全角空格）视为行内注释一并剥离，
///   与 bash source 同规则——否则 .env 风格的行内注释会混进值，曾致后端 boolean 属性
///   绑定失败起不来；值内紧贴的 `#`（如含 # 的路径）不受影响。约定：env 文件注释一律独立成行
fn load_desktop_env(dir: &std::path::Path) -> (Vec<(String, String)>, Vec<String>) {
    let Ok(text) = std::fs::read_to_string(dir.join("desktop.env")) else {
        return (Vec::new(), Vec::new());
    };
    let (parsed_env, parsed_args, stripped) = parse_desktop_env(&text);
    if stripped > 0 {
        log_line(&format!(
            "[desktop] desktop.env 剥离 {stripped} 处行内注释；env 文件注释请独立成行"
        ));
    }
    (parsed_env, parsed_args)
}

/// 纯解析函数（便于单测）：返回 (环境变量对, JVM 参数, 剥离行内注释处数)
fn parse_desktop_env(text: &str) -> (Vec<(String, String)>, Vec<String>, usize) {
    let mut env = Vec::new();
    let mut args = Vec::new();
    let mut stripped = 0;
    for line in text.lines() {
        let mut line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        // 行内注释：# 前有空白才截断（与 bash source 同规则；值内紧贴的 # 属于值本身）
        let comment_pos = line.char_indices().position(|(i, c)| {
            c == '#' && line[..i].chars().last().is_some_and(char::is_whitespace)
        });
        if let Some(pos) = comment_pos {
            let cut = line[..pos].trim_end();
            if !cut.is_empty() {
                line = cut;
                stripped += 1;
            }
        }
        if let Some(rest) = line.strip_prefix("JAVA_ARGS=") {
            args.extend(rest.split_whitespace().map(|s| s.to_string()));
        } else if let Some((k, v)) = line.split_once('=') {
            let (k, v) = (k.trim(), v.trim());
            if !k.is_empty() && !v.is_empty() {
                env.push((k.to_string(), v.to_string()));
            }
        }
    }
    (env, args, stripped)
}

fn spawn_backend(
    java: &PathBuf,
    jar: &PathBuf,
    port: u16,
    env_overrides: &[(String, String)],
    extra_args: &[String],
    out: Stdio,
    err: Stdio,
) -> std::io::Result<Child> {
    let mut cmd = Command::new(java);
    // JVM 参数必须在 -jar 之前，程序参数（--server.port）在 -jar 之后
    for a in extra_args {
        cmd.arg(a);
    }
    cmd.arg("-jar")
        .arg(jar)
        .arg(format!("--server.port={port}"))
        .env("SERVER_ADDRESS", "127.0.0.1");
    for (k, v) in env_overrides {
        cmd.env(k, v);
        log_line(&format!("[desktop] env {k}={v}"));
    }
    // 父进程守卫（A 侧）：把本壳 pid 告诉后端，壳被强杀/崩溃/SIGHUP 时
    // RunEvent::Exit 不触发、reap_backend 没机会跑，后端靠这条 pid 自查父死而自行收尾。
    // 必须放在 env_overrides 之后设置：desktop.env 里的同名项不能静默关掉守卫，
    // 否则壳死了后端照旧变孤儿（用户改了 env 文件却不知道守卫已失效）。
    cmd.env("HIMATE_PARENT_PID", std::process::id().to_string())
        .env("HIMATE_PARENT_WATCH_ENABLED", "true");
    // GUI 父进程的 stdin 是无效句柄，别让子进程继承；CWD 对齐 jar+bat 版的 cd %~dp0
    cmd.stdin(Stdio::null());
    if let Some(dir) = jar.parent() {
        cmd.current_dir(dir);
    }
    // 诊断：完整记录启动命令，sidecar 启动问题一个日志看全
    log_line(&format!(
        "[desktop] spawn: \"{}\" {} -jar \"{}\" --server.port={}",
        java.display(),
        extra_args.join(" "),
        jar.display(),
        port
    ));
    cmd.stdout(out).stderr(err);
    // GUI 进程拉起 console 子进程会闪黑框，CREATE_NO_WINDOW 压掉
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000);
    }
    cmd.spawn()
}

/// 端口选择：从固定 18089 起依次向上探测（18089+N），首个可用即用。
/// 探测用 0.0.0.0 绑定（wildcard 绑定成功 = 该端口完全空闲，后端无论绑
/// 127.0.0.1 还是 0.0.0.0 都起得来）。段内全占时失败：随机端口对外部集成
/// 不可预期，宁可明确报错（setup 线程会弹系统通知）；每次顺延都留日志，
/// 排查「为什么端口不是 18089」全靠它。
fn pick_port() -> Result<u16, String> {
    for offset in 0..PORT_PROBE_ATTEMPTS {
        let port = FIXED_PORT + offset;
        match TcpListener::bind((std::net::Ipv4Addr::UNSPECIFIED, port)) {
            Ok(listener) => {
                drop(listener);
                return Ok(port);
            }
            Err(e) => {
                log_line(&format!("[desktop] 端口 {port} 被占用（{e}），顺延下一个"));
            }
        }
    }
    Err(format!(
        "端口 {}–{} 均被其他程序占用，无法启动后端；请释放端口后重试",
        FIXED_PORT,
        FIXED_PORT + PORT_PROBE_ATTEMPTS - 1
    ))
}

/// sidecar 启动结果：就绪 / 进程已死（带退出码）/ 超时。
enum BackendStart {
    Ready,
    /// 进程已退出；None = 被信号终止（Windows 下一般不出现）
    Died(Option<i32>),
    TimedOut,
}

/// 轮询 /runtime/ready，同时盯 sidecar 进程本身：JVM 起不来（坏 jar/端口冲突等）
/// 时快速失败并带回退出码，不让用户对着启动画面傻等满超时。
fn wait_backend_ready(app: &AppHandle, port: u16, timeout: Duration) -> BackendStart {
    let deadline = Instant::now() + timeout;
    while Instant::now() < deadline {
        if ready_once(port) {
            return BackendStart::Ready;
        }
        if let Ok(mut guard) = app.state::<Backend>().0.lock() {
            if let Some(child) = guard.as_mut() {
                if let Ok(Some(status)) = child.try_wait() {
                    return BackendStart::Died(status.code());
                }
            }
        }
        std::thread::sleep(Duration::from_millis(400));
    }
    BackendStart::TimedOut
}

/// 裸 HTTP 探测 /runtime/ready：避免为 localhost 引入 TLS/HTTP 客户端依赖。
/// 端点唯一且只在 Web 容器监听后可达，回 200 即代表就绪。
fn ready_once(port: u16) -> bool {
    let mut stream = match std::net::TcpStream::connect(("127.0.0.1", port)) {
        Ok(s) => s,
        Err(_) => return false,
    };
    if stream.set_read_timeout(Some(Duration::from_secs(2))).is_err() {
        return false;
    }
    let req = format!(
        "GET /api/v1/himate/runtime/ready HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\n\r\n"
    );
    if stream.write_all(req.as_bytes()).is_err() {
        return false;
    }
    let mut buf = Vec::new();
    if stream.read_to_end(&mut buf).is_err() {
        return false;
    }
    String::from_utf8_lossy(&buf).starts_with("HTTP/1.1 200")
}

/// 统一回收 sidecar：从 state 取出（幂等）→ kill → wait 兜尸。
/// 所有失败路径与 RunEvent::Exit 都走这里，保证子进程不留孤儿。
fn reap_backend(app: &AppHandle, why: &str) {
    let state = app.state::<Backend>();
    // 尾部 if-let 必须带分号：作为尾表达式时 lock() 的临时 Result 会借住 state
    // 活到绑定析构之后（E0597），分号让临时值先落地
    if let Ok(mut guard) = state.0.lock() {
        if let Some(mut child) = guard.take() {
            log_line(&format!("[desktop] 回收 sidecar（{why}）"));
            let _ = child.kill();
            let _ = child.wait();
        }
    };
}

/// 启动期清理历史孤儿 sidecar（Linux）：壳异常退出时 RunEvent::Exit 不触发，
/// reap_backend 没机会跑，留下的 JVM 会一直占着桌面端口段。本函数只做一次扫描，
/// 判据见 [`orphan::is_orphan_sidecar`]：桌面 jar 名 + 桌面端口段 + 父进程已死三条齐备。
/// 发 SIGTERM 让它走 JVM shutdown hook 正常收尾（不 SIGKILL，避免丢未落盘状态）。
fn reap_stale_orphans() {
    let self_pid = std::process::id();
    let found = orphan::scan_orphans(self_pid);
    if found.is_empty() {
        return;
    }
    for o in &found {
        log_line(&format!(
            "[desktop] 清理孤儿 sidecar: pid={} port={}",
            o.pid, o.port
        ));
        if !orphan::terminate(o.pid) {
            log_line(&format!("[desktop] 孤儿 pid={} 发送 SIGTERM 失败", o.pid));
        }
    }
    // 给 JVM 一点收尾时间（shutdown hook 落盘 + 释放端口），再交给 pick_port 探测。
    // 不无限等：真赖着不走的进程由 pick_port 顺延兜底。
    std::thread::sleep(Duration::from_millis(1500));
}

fn sidecar_log_path() -> Option<PathBuf> {
    let home = std::env::var_os("USERPROFILE")
        .filter(|v| !v.is_empty())
        .or_else(|| std::env::var_os("HOME").filter(|v| !v.is_empty()))?;
    let dir = PathBuf::from(home).join(".himate").join("logs");
    std::fs::create_dir_all(&dir).ok()?;
    Some(dir.join("desktop-sidecar.log"))
}

/// sidecar 日志是后端 CONSOLE appender 的全量镜像（logback 只对 himate.log 轮转），
/// 壳在每次启动前做兜底轮转：超 32MB 翻一代（.log → .log.1），防长期挂机撑爆磁盘。
const SIDECAR_LOG_ROTATE_BYTES: u64 = 32 * 1024 * 1024;

fn rotate_sidecar_log_if_needed(path: &std::path::Path) {
    let Ok(meta) = std::fs::metadata(path) else {
        return; // 首次启动文件还不存在
    };
    if meta.len() < SIDECAR_LOG_ROTATE_BYTES {
        return;
    }
    let mut old = path.as_os_str().to_owned();
    old.push(".1");
    let old = PathBuf::from(old);
    let _ = std::fs::remove_file(&old); // Windows 下 rename 不能覆盖已存在目标
    if std::fs::rename(path, &old).is_ok() {
        log_line(&format!(
            "[desktop] sidecar 日志超 32MB，已翻代为 {}",
            old.display()
        ));
    }
}

fn sidecar_log_file() -> Result<std::fs::File, String> {
    let path = sidecar_log_path()
        .unwrap_or_else(|| std::env::temp_dir().join("himate-desktop-sidecar.log"));
    rotate_sidecar_log_if_needed(&path);
    std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(&path)
        .map_err(|e| format!("打开 sidecar 日志失败 {}: {e}", path.display()))
}

fn log_line(msg: &str) {
    if let Some(path) = sidecar_log_path() {
        if let Ok(mut f) = std::fs::OpenOptions::new().create(true).append(true).open(path) {
            let _ = writeln!(f, "{msg}");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_desktop_env_strips_inline_comments() {
        let text = "# 整行注释\n\
HIMATE_DB_PATH=D:/apps/himate/data/db/himate.db\n\
AGENT_WEB_FETCH_JINA=true          # 直抓正文不足时降级 r.jina.ai（URL 会发送给该第三方）\n\
JAVA_ARGS=-Xms256m -Xmx1024m # JVM 参数\n\
TAB_KEY=a\t# 制表符后注释\n\
KEY=abc#def\n\
EMPTY=\n";
        let (env, args, stripped) = parse_desktop_env(text);
        assert_eq!(stripped, 3, "空格/制表符后 # 均计为剥离，紧贴 # 不算");
        let get = |k: &str| {
            env.iter()
                .find(|(key, _)| key == k)
                .map(|(_, v)| v.as_str())
        };
        assert_eq!(get("HIMATE_DB_PATH"), Some("D:/apps/himate/data/db/himate.db"));
        assert_eq!(get("AGENT_WEB_FETCH_JINA"), Some("true"), "行内注释不得混入值");
        assert_eq!(get("TAB_KEY"), Some("a"));
        assert_eq!(get("KEY"), Some("abc#def"), "值内紧贴的 # 属于值本身");
        assert_eq!(get("EMPTY"), None);
        assert_eq!(args, vec!["-Xms256m", "-Xmx1024m"]);
    }

    #[test]
    fn parse_desktop_env_comment_only_value_line_kept_out() {
        // TAVILY_API_KEY=  # 说明文字：剥完注释后值为空，与原逻辑一致不注入
        let text = "TAVILY_API_KEY=                    # Tavily 云端搜索\n";
        let (env, _args, stripped) = parse_desktop_env(text);
        assert_eq!(stripped, 1);
        assert!(env.is_empty());
    }
}
