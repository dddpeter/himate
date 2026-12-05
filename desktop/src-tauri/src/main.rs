// HiMate 桌面壳（PLAN-DESKTOP）：Spring Boot 后端作为 sidecar。
// 壳负责：选空闲端口 → 拉起 JVM → 轮询 /runtime/ready → 导航主窗口；
// 窗口加载的是后端伺服的 UI（同源，不用 Tauri IPC，页面零改动）。
#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use std::io::{Read, Write};
use std::net::TcpListener;
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::Mutex;
use std::time::{Duration, Instant};

use tauri::{AppHandle, Manager, RunEvent, WebviewUrl, WebviewWindowBuilder};

/// 共享 sidecar 句柄：退出事件统一回收。
struct Backend(Mutex<Option<Child>>);

fn main() {
    tauri::Builder::default()
        // 单实例必须最先注册：二次启动聚焦已有窗口后自动退出
        .plugin(tauri_plugin_single_instance::init(|app, _argv, _cwd| {
            if let Some(w) = app.get_webview_window("main") {
                let _ = w.unminimize();
                let _ = w.show();
                let _ = w.set_focus();
            }
        }))
        .manage(Backend(Mutex::new(None)))
        .setup(|app| {
            setup_tray(app.handle())?;
            let handle = app.handle().clone();
            // 后端启动放独立线程，不阻塞 Tauri 主线程；就绪后再导航主窗口
            std::thread::spawn(move || {
                if let Err(e) = launch_backend(&handle) {
                    log_line(&format!("[desktop] 启动失败: {e}"));
                }
            });
            Ok(())
        })
        .build(tauri::generate_context!())
        .expect("Tauri 应用构建失败")
        .run(|app, event| {
            if let RunEvent::Exit = event {
                kill_backend(app);
            }
        });
}

/// 托盘：显示主窗口 / 退出。
fn setup_tray(app: &AppHandle) -> tauri::Result<()> {
    use tauri::menu::{MenuBuilder, MenuItem};
    let show = MenuItem::with_id(app, "show", "显示 HiMate", true, None::<&str>)?;
    let quit = MenuItem::with_id(app, "quit", "退出 HiMate", true, None::<&str>)?;
    let menu = MenuBuilder::new(app).item(&show).separator().item(&quit).build()?;
    let mut builder = tauri::tray::TrayIconBuilder::with_id("main-tray")
        .tooltip("HiMate")
        .menu(&menu)
        .show_menu_on_left_click(true)
        .on_menu_event(|app, event| match event.id().as_ref() {
            "show" => {
                if let Some(w) = app.get_webview_window("main") {
                    let _ = w.unminimize();
                    let _ = w.show();
                    let _ = w.set_focus();
                }
            }
            "quit" => app.exit(0),
            _ => {}
        });
    if let Some(icon) = app.default_window_icon() {
        builder = builder.icon(icon.clone());
    }
    builder.build(app)?;
    Ok(())
}

/// 选空闲端口 → 拉起后端 → 轮询就绪 → 导航主窗口。
fn launch_backend(app: &AppHandle) -> Result<(), String> {
    let (java, jar) = locate_backend(app)?;
    let port = pick_free_port()?;

    // sidecar 输出落到与后端同一日志目录，排查问题一个地方看全
    let log_out = sidecar_log_file()?;
    let log_err = log_out
        .try_clone()
        .map_err(|e| format!("复制日志句柄失败: {e}"))?;
    let mut child = spawn_backend(&java, &jar, port, Stdio::from(log_out), Stdio::from(log_err))
        .map_err(|e| format!("启动后端失败 java={}: {e}", java.display()))?;

    // 先建隐藏窗口加载本地兜底页，就绪后再导航，避免白屏/连接拒绝闪现
    let window = WebviewWindowBuilder::new(app, "main", WebviewUrl::App("index.html".into()))
        .title("HiMate")
        .inner_size(1280.0, 840.0)
        .min_inner_size(960.0, 640.0)
        .visible(false)
        .build()
        .map_err(|e| format!("创建主窗口失败: {e}"))?;

    if wait_ready(port, Duration::from_secs(120)) {
        // 交给统一回收：退出时杀进程
        *app.state::<Backend>().0.lock().unwrap() = Some(child);
        let url: tauri::Url = format!("http://127.0.0.1:{port}/")
            .parse()
            .map_err(|e| format!("URL 解析失败: {e}"))?;
        window.navigate(url).map_err(|e| format!("导航失败: {e}"))?;
        let _ = window.show();
        let _ = window.set_focus();
        Ok(())
    } else {
        let _ = child.kill();
        let _ = child.wait();
        let _ = window.eval(
            "document.querySelector('.status').textContent = '后端 120 秒内未就绪，请查看 ~/.himate/logs/ 下的日志';",
        );
        let _ = window.show();
        Err(format!("后端未就绪（端口 {port}）"))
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
    let res = app
        .path()
        .resource_dir()
        .map_err(|e| format!("解析资源目录失败: {e}"))?;
    let java = if cfg!(windows) {
        res.join("runtime/bin/java.exe")
    } else {
        res.join("runtime/bin/java")
    };
    let jar = res.join("himate-app.jar");
    if !java.is_file() {
        return Err(format!("缺少内置 JRE: {}", java.display()));
    }
    if !jar.is_file() {
        return Err(format!("缺少后端 jar: {}", jar.display()));
    }
    Ok((java, jar))
}

fn spawn_backend(
    java: &PathBuf,
    jar: &PathBuf,
    port: u16,
    out: Stdio,
    err: Stdio,
) -> std::io::Result<Child> {
    let mut cmd = Command::new(java);
    cmd.arg("-jar")
        .arg(jar)
        .arg(format!("--server.port={port}"))
        .env("SERVER_ADDRESS", "127.0.0.1")
        .stdout(out)
        .stderr(err);
    // GUI 进程拉起 console 子进程会闪黑框，CREATE_NO_WINDOW 压掉
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000);
    }
    cmd.spawn()
}

/// bind 127.0.0.1:0 拿空闲端口后立刻释放；有极小竞态窗口，
/// Spring 起不来时轮询会失败并给出明确错误，v1 接受（见 PLAN-DESKTOP）。
fn pick_free_port() -> Result<u16, String> {
    let listener = TcpListener::bind(("127.0.0.1", 0)).map_err(|e| e.to_string())?;
    let port = listener.local_addr().map_err(|e| e.to_string())?.port();
    drop(listener);
    Ok(port)
}

fn wait_ready(port: u16, timeout: Duration) -> bool {
    let deadline = Instant::now() + timeout;
    while Instant::now() < deadline {
        if ready_once(port) {
            return true;
        }
        std::thread::sleep(Duration::from_millis(400));
    }
    false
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

fn kill_backend(app: &AppHandle) {
    let state = app.state::<Backend>();
    if let Ok(mut guard) = state.0.lock() {
        if let Some(mut child) = guard.take() {
            let _ = child.kill();
            let _ = child.wait();
        }
    }
}

fn sidecar_log_path() -> Option<PathBuf> {
    let home = std::env::var_os("USERPROFILE")
        .filter(|v| !v.is_empty())
        .or_else(|| std::env::var_os("HOME").filter(|v| !v.is_empty()))?;
    let dir = PathBuf::from(home).join(".himate").join("logs");
    std::fs::create_dir_all(&dir).ok()?;
    Some(dir.join("desktop-sidecar.log"))
}

fn sidecar_log_file() -> Result<std::fs::File, String> {
    let path = sidecar_log_path()
        .unwrap_or_else(|| std::env::temp_dir().join("himate-desktop-sidecar.log"));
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
