# 桌面化（PLAN-DESKTOP）对抗性评审 — 2026-12-05

- **范围**：`318f1ef..53a179e`（PLAN 文档、`/runtime/ready` 端点、Tauri 2 壳、desktop.yml CI、ARCHITECTURE 2.1）
- **方法**：假设每个环节以最坏方式失败——竞态抢占、资源泄漏、平台差异、构建成功但产物不可用、共享文件双写——逐条定级处置
- **结论**：**6 项修复 / 6 项记录在案不改 / 3 项 CI 首跑观察**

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

### F6（P3）托盘 API 用了 Tauri 2.2 已改名的旧方法

`show_menu_on_left_click` 在 Tauri 2.2 起弃用、更名 `menu_on_left_click`；依赖解析 `tauri = "2"`
会拿到最新 2.x，弃用名随时可能在某个 minor 版本移除——CI 上是定时炸弹。

**修复**（本次）：改用 `menu_on_left_click(true)`。

### F7（P3）desktop.yml 无超时与并发防护

手动 `workflow_dispatch` 连点两次 = 两套三平台全量编译并发空烧 runner；无 `timeout-minutes`
时构建挂死按默认 6 小时上限计费。

**修复**（本次）：workflow 级 `concurrency`（同 ref 取消旧构建）+ job 级 `timeout-minutes: 90`（首跑无 Rust 缓存留足余量）。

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
- **O3 `tauri = "2"` 实际解析版本**与全部用到的 API 签名（`navigate`/`eval`/`menu_on_left_click`）的兼容性——CI 首跑即全量编译验证

## 顺带核实的信任项

- `--compress zip-6` 与全模块 jlink 在 JDK 21 可用且产出 `bin/java.exe`（本机实证，70 模块）
- 前端/desktop 锁文件与 `npm ci` 同步（dry-run 验证）
- `desktop/dist` 入库的 gitignore 放行（`!desktop/dist/` + `**` 双条目）真实生效
- `tauri.conf.json` `resources/*` glob 落点与 Rust 侧 `resource_dir()` 拼接路径一致
- `RuntimeInfoService.readyInfo` 轻量口径与单测覆盖（含「不含 paths/java」负断言）
