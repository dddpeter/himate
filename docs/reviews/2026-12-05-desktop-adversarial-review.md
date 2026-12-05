# 桌面化（PLAN-DESKTOP）对抗性评审 — 2026-12-05

- **范围**：`318f1ef..53a179e`（PLAN 文档、`/runtime/ready` 端点、Tauri 2 壳、desktop.yml CI、ARCHITECTURE 2.1）
- **方法**：假设每个环节以最坏方式失败——竞态抢占、资源泄漏、平台差异、构建成功但产物不可用、共享文件双写——逐条定级处置
- **结论**：**10 项修复 / 6 项记录在案 / 3 项 CI 首跑观察**（O2 已由本机 MSI 打包实测部分关闭，O3 已由本机首次全量编译+运行实测关闭）

## 已修复

### F1（P0）CI jlink `--strip-native-commands` 剥掉 java 启动器 → 产物必坏

`desktop.yml` 给 jlink 加了 `--strip-native-commands`。本机 JDK 21.0.9 实证：该参数会把
`bin/java.exe`/`javaw.exe` 从运行时镜像剥掉（只剩 `java.dll`），而壳靠 `runtime/bin/java`
拉起 sidecar。**构建全程绿灯，发布的包首启必报「缺少内置 JRE」——最坏类别：测试通过、产物报废。**

**修复**（`95be617`）：去掉该参数；同机把 CI 同款命令（全模块 70 个 + `--compress zip-6` + java.exe 存在性）完整跑通验证。

### F2（P1）启动窗口期孤儿 sidecar JVM

child 原本在 `wait_ready` 成功后才进 `Backend` state。启动窗口（最长 120s）内用户关窗/托盘退出：
`RunEvent::Exit` 按 state 回收，此时 state 为空 → **孤儿 JVM 占端口、占内存、写日志**；
窗口创建失败同理泄漏。

**修复**（`44eeed9`）：spawn 成功即入 state；全部失败路径与 Exit 统一走 `reap_backend`
（幂等 take + kill + wait），任何时点退出都不留孤儿。

### F3（P1）JVM 提前死亡时启动画面傻等满超时

轮询只盯端口：坏 jar / 端口冲突导致 JVM 秒退时，用户对着「正在启动…」等满 120 秒才见报错。

**修复**（`44eeed9`）：`wait_backend_ready` 每轮顺带 `try_wait()`，进程死则带退出码
秒级失败，兜底页直接显示「后端启动失败（退出码 N）」。

### F4（P2）desktop-sidecar.log 无轮转，长期挂机撑爆磁盘

logback root 同时挂 CONSOLE appender（`logback-spring.xml:60-63`）→ 桌面模式下
`~/.himate/logs/desktop-sidecar.log` 是**全量日志的无轮转镜像**（himate.log 20MB×14 天有治理，这份没有）。
桌面形态=长期挂机，GB 级只是时间问题。

**修复**（本次）：壳在每次启动前兜底轮转——超 32MB 翻一代（`.log → .log.1`，先删旧代再 rename，
规避 Windows rename 不覆盖）。运行期增长仍可能，真正的治理属于 logback 侧，v1 接受此粒度。

### F5（P2）导航失败把用户晾在隐藏窗口

`navigate` 失败的路径里 kill 了后端、返回了 Err，但窗口仍隐藏：用户看到的是「点了没反应」的僵尸壳。

**修复**（本次）：导航失败先 `eval` 写入错误文案再 `show()`，与其他失败路径口径一致。

### F6（P3）托盘 API 名称随 Tauri 版本反复——以编译警告为准

初判（方向错误）：以为 2.2 起 `show_menu_on_left_click` 弃用改名 `menu_on_left_click`，遂改名。
本机装好工具链（tauri 实际解析 **2.13.0**）编译后警告显示事实相反：**2.2 曾改名 `menu_on_left_click`，
后续版本弃用新名、回归 `show_menu_on_left_click`**——原脚本的名称本来就是现行 API。
处置：回退原名并注释记录改名反复史。教训：无本地工具链时对「新旧 API 谁弃用」的方向判断不可信，
以编译警告/文档版本线为准；两个名字在 2.13 均可编译（弃用仅警告）。

### F7（P3）desktop.yml 无超时与并发防护

手动 `workflow_dispatch` 连点两次 = 两套三平台全量编译并发空烧 runner；无 `timeout-minutes`
时构建挂死按默认 6 小时上限计费。

**修复**（本次）：workflow 级 `concurrency`（同 ref 取消旧构建）+ job 级 `timeout-minutes: 90`（首跑无 Rust 缓存留足余量）。

### F8（P1）本地开发链路两处断裂——「装好 rustup 就能 tauri dev」按文档走不通

PLAN-DESKTOP 与 ARCHITECTURE 2.1 的本机开发路径在本机首编译时双双失败：

1. **resources glob 编译期校验**：`bundle.resources: ["resources/*"]` 由 `tauri-build` 在 build.rs
   阶段校验，`desktop/src-tauri/resources/` 只有 CI 流水线才组装，本地 `tauri dev`/`cargo run` 直接
   `glob pattern resources/* path not found`——且失败后 `tauri dev` 进入 watch 模式静默等待，
   配合管道缓冲的日志表现为「卡死」（实为 CLI 等文件变更重试）。
2. **E0597 借用错误（自脚手架就带病）**：`reap_backend`（原 `kill_backend` 同模式）中 if-let 是函数
   尾表达式，`lock()` 的临时 `Result` 借住 `state` 绑定活到析构之后。整个工程此前从未被任何工具链
   编译过，CI 首跑同样会栽在这里。

**修复**（本次）：E0597 尾表达式补分号 + 注释；`desktop/src-tauri/resources/` 入 .gitignore（构建组装物，
目录须存在）；ARCHITECTURE 2.1 本机开发条目补充前置说明；本机开发直接 `cargo run`（等同 dev，日志
实时不缓冲）。另：首次编译顺带验证 O3——tauri 2.13.0 下全部 API（navigate/eval/TrayIcon/envs）编译通过。

### F9（P0，本机安装实测连环暴露）打包资源三重坑——glob 丢目录 / 显式路径布局 / verbatim 路径 CNFE

三个复合问题让「构建成功」的 MSI 装出来根本起不来，且 CI 首跑完全发现不了：

1. **glob 丢目录**：`bundle.resources: ["resources/*"]` 下，文件条目（himate-app.jar）进包、
   目录条目（runtime/）整个被丢弃——MSI 文件表只有 2 条（exe+jar），内置 JRE 缺失，
   F1 的 jlink 修复会以「缺少内置 JRE」换个姿势复发。
2. **显式路径保留完整布局**：改成显式条目（`resources/himate-app.jar`、`resources/runtime`）后，
   产物按 `<resource_dir>/resources/...` 落位（非 glob 路径保留全相对路径），
   壳内 resource_dir 拼接需同步带 `resources/` 前缀。
3. **verbatim 路径 CNFE**：tauri `resource_dir()` 在 Windows 返回 `\\?\D:\...` verbatim 路径，
   java 启动器对它**读得出 jar 清单却加载不了类条目**（CNFE JarLauncher）——手动同命令正常、
   壳 spawn 必挂，一度像灵异问题（stdin/CWD/spawn 上下文逐一排除后才锁定）。
   `plain_path()` 剥前缀（含 `\\?\UNC\` 还原）后一次通过。

修复：tauri.conf.json 显式两条 + main.rs 前缀拼接 + plain_path。实测：MSI 文件表 404 条
（java.exe/88 dll/jar 全在），安装后 runtime API 指向 D:\apps\himate\data、原 8090 库
10 个会话全量可见。

**教训：`msiexec REINSTALL=ALL REINSTALLMODE=vomus` 在同版本维护式安装下会静默空转**
（/passive 吞掉全部提示，「REINSTALL-DONE」是假象，产物 exe mtime 不变）——
三轮「修复无效」的假结论皆源于此。升级验证必须核对产物 exe 的 mtime；
「CI 首跑」验证不了产物内容与安装行为，本机安装实测是唯一可靠的端到端手段。

### F10（P2，新增能力）desktop.env 实例配置机制

桌面版要能沿用既有安装（D:\apps\himate）的数据目录，对位 jar+bat 版的 config.bat：
壳在 jar 旁支持可选 `desktop.env`——`KEY=VALUE` 注入 sidecar 环境变量（Spring relaxed
binding：HIMATE_DB_PATH→himate.db.path、STORAGE_LOCALPATH→storage.local-path、
HIMATE_MEMORYDIR→himate.memory-dir、HIMATE_LOGDIR→himate.log.dir），`JAVA_ARGS=` 追加
JVM 参数（置于 -jar 之前）。本机实测：runtime API 四路径全部指到 D:\apps\himate\data，
原库 10 个会话全量可见，数据零迁移；桌面版与 bat 版可共存同目录、共用同一套 data\
（注意：同一数据库不要两实例同时写）。

## 记录在案，不改

### R1 端口竞态 → 本机攻击者抢占端口 → 壳导航到攻击者页面（钓鱼）

`pick_free_port` 释放后到 Spring bind 之间（秒级），本机恶意进程可抢占该端口并在
`/runtime/ready` 上回 200，壳会把带 HiMate 标识的窗口导航到攻击者内容。
**攻击面定界**：Tauri capability（`capabilities/default.json`）未声明 `remote.urls`，
对 `http://127.0.0.1:<port>` 这类远程源**不授予任何 IPC 权限**，页面只有同源 HTTP 面；
前置条件是本机已有恶意进程——它已有比钓鱼更强的手段。缓解成本（壳持有 socket 传递/
SO_REUSEADDR 重设计）与收益不成比例。PLAN-DESKTOP 已声明该竞态可接受 → **维持接受**。

### R2 `/runtime/ready` 的暴露面（新端点是否绕过本地锁）

验证三层：① `LocalOnlyFilter` 以 `@Component` 注册，Spring Boot 默认映射 `/*`，新端点在覆盖内；
② `application.yml` `server.address: ${SERVER_ADDRESS:127.0.0.1}` 默认回环；
③ 壳显式再设 `SERVER_ADDRESS=127.0.0.1`。端点返回的 name/version/port/pid 无敏感内容 → **不成立**。

### R3 SSE 在系统 WebView 的流式可用性

WebKitGTK 会对 gzip 压缩的 SSE 做缓冲（Linux 桌面变「伪流式」的著名坑）。
核查：yml 无 `server.compression`、代码无压缩配置 → Spring Boot 默认关闭压缩 → **不成立**。

### R4 互斥锁中毒时回收被静默跳过

`reap_backend` 对 `lock()` Err 静默放行。毒化前提是持锁线程 panic，而两个持锁段
（入 state / try_wait 检查）均无 panic 点 → 概率可忽略 → **接受**。

### R5 就绪探测通过瞬间后端死亡 → 导航到死端口

毫秒级窗口，且后果即 F5 的导航失败兜底（错误文案 + 亮窗）→ **接受**。

### R6 120s/400ms 轮询参数

loopback connect 拒绝即时返回，空转成本可忽略；120s 对冷启动（实测量级 5–15s）余量充足 → **不是问题**。

## CI 首跑观察项（本机无 Rust 工具链，无法本地验证）

- **O1 AppImage/deb 里 jlink 二进制的执行位**：`runtime/bin/java` 若在打包链路丢 +x 则 Linux 包首启失败
- **O2 WiX 组件数**：jlink 全镜像约上千文件进 MSI，构建时长可能明显变长（F7 的 90 分钟上限留了余量）
- **O3 `tauri = "2"` 实际解析版本**与全部用到的 API 签名的兼容性——**已关闭**：本机首次全量编译解析为 tauri 2.13.0，全部 API（navigate/eval/TrayIcon/envs）编译通过（托盘方法名曲折见 F6）

## 顺带核实的信任项

- `--compress zip-6` 与全模块 jlink 在 JDK 21 可用且产出 `bin/java.exe`（本机实证，70 模块）
- 前端/desktop 锁文件与 `npm ci` 同步（dry-run 验证）
- `desktop/dist` 入库的 gitignore 放行（`!desktop/dist/` + `**` 双条目）真实生效
- `tauri.conf.json` `resources/*` glob 落点与 Rust 侧 `resource_dir()` 拼接路径一致
- `RuntimeInfoService.readyInfo` 轻量口径与单测覆盖（含「不含 paths/java」负断言）

## 本机全链路实测（2026-12-05 14:06）

工具链：rustc/cargo 1.100.1（rsproxy 镜像安装）+ VS Build Tools 17.14（MSVC 14.44.35207 + Win SDK 10.0.26100）。
`cargo run`（env 覆盖 `HIMATE_DESKTOP_JAVA`/`HIMATE_DESKTOP_JAR`）实跑结果：

- 壳 `himate.exe` 拉起 → bind 空闲端口 **54743** → sidecar 4.1s 就绪（Spring 日志正确落到 `desktop-sidecar.log`）
- `/api/v1/himate/runtime/ready` 返回 `{"ready":true,"port":"54743","pid":42188,...}`，壳据此导航主窗口成功
- 本次走 env 覆盖路径；**打包资源路径（resource_dir + jlink）仍以 CI 产物为准**（O1/O2 待 CI 首跑）

运维备注：`tauri dev` 编译失败会进 watch 模式静默等文件变更重试，配合缓冲日志极像「卡死」——
本机开发一律 `cargo run`。关闭主窗口 = 应用退出 = `RunEvent::Exit` 按 state 强杀 sidecar，可在
任务管理器观察到 java 进程随之消失（F2 修复的可观测验证点）。
