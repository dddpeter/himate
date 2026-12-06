# PLAN-DESKTOP — HiMate 桌面化：Tauri 2 + Java sidecar（v1 三平台）

## Context（决策记录）

- 已拍板：UI 壳用 **Tauri 2**（Rust，系统 WebView），Spring Boot 后端作为 **sidecar 进程**；v1 覆盖 **Windows(MSI) / macOS(DMG) / Linux(deb+AppImage)**。
- **前端零改动**：Tauri 窗口直接加载 Spring 伺服的 `http://127.0.0.1:<port>/`——UI 与 API 同源（零 CORS/零路径改动），Tauri IPC 完全不用，能力无损失。SSE 在系统 WebView 里就是普通 HTTP。
- 后端不重写：LangChain4j / MCP / Shell / 领券 / 记忆全在 JVM 侧，保持 Spring Boot 单体；壳只负责窗口、托盘、单实例、sidecar 生命周期。
- 数据布局 `~/.himate` 一字不动，桌面版与 jar+bat 版共用数据，老用户无感迁移；`LocalOnlyFilter` 锁回环的既有安全模型天然契合桌面形态。
- 现有 `scripts/package`（jar+bat）过渡期保留并行，桌面化是增量。
  **【2026-12-05 更新】桌面 MSI 实测可用并完成 D:\apps\himate 生产迁移后，jar+bat 打包链路已退役删除（scripts/package/ + build-package.sh），桌面版为唯一分发形态；已装实例（如 D:\apps\himate 的 start.bat）不受影响，`desktop.env` 对位 config.bat 支持共存共数据。落地过程坑清单见 docs/reviews/2026-12-05-desktop-adversarial-review.md（F1-F10）。**
- 桌面构建：CI 三平台（desktop.yml）；**Linux 本机构建已验证（2026-12-05）**——`desktop/build-deb.sh` 一键产 deb（对齐 CI Linux 矩阵，jlink 运行时 + tauri bundle，产物 147M，实机安装拉起通过）；本机 cargo 1.97.1 就位，`cargo tauri dev` 可直跑。

## 阶段 0 —— 后端解耦（本次落地）

- 新增 `GET /api/v1/himate/runtime/ready`：轻量就绪端点（`ready/name/version/port/pid/uptimeSeconds`），供壳轮询。**不复用 `snapshot()`**——那会遍历日志/目录文件系统，太重。
- 端口注入：Spring 原生支持 `--server.port=<p>` 与 `SERVER_PORT`（零代码改动，壳侧固定传入）；`SERVER_ADDRESS=127.0.0.1` 由壳显式设置（yml 默认已是回环）。
- 停机语义：壳退出时 `child.kill()` 强杀 sidecar（Windows 下 TerminateProcess 不走 Spring shutdown hook）。SQLite 事务可崩溃恢复，与「关掉 jar 控制台」同级容忍，v1 接受；优雅停机留阶段 3。

## 阶段 1 —— desktop/ Tauri 壳（本次脚手架）

- `desktop/src-tauri`（Rust）：
  1. `TcpListener` bind `127.0.0.1:0` 选空闲端口（有极小竞态窗口，Spring 起不来时轮询会失败并报错，可接受）；
  2. 启动 JVM：`resources/runtime/bin/java -jar resources/himate-app.jar --server.port=<p>`，stdout/stderr 重定向 `~/.himate/logs/desktop-sidecar.log`（Windows 加 `CREATE_NO_WINDOW` 防黑框）；
  3. 隐藏窗口先加载本地兜底页（`desktop/dist/index.html`「启动中…」），裸 HTTP 轮询 `/runtime/ready`（std TcpStream，不引 TLS 依赖），120s 超时；
  4. 就绪后 `navigate` 到 `http://127.0.0.1:<port>/` 并显示主窗口；超时则显示兜底页错误文案；
  5. 单实例（`tauri-plugin-single-instance`，二次启动聚焦已有窗口）；托盘（显示 / 退出）；`RunEvent::Exit` 统一杀 sidecar。
- 后端定位：`HIMATE_DESKTOP_JAVA` / `HIMATE_DESKTOP_JAR` 环境变量可显式覆盖（本机 dev），否则用打包资源。
- 图标：`npx tauri icon backend/src/main/resources/static/logo-512.png` 生成，`icons/` 入库。

## 阶段 2 —— 打包分发（GitHub Actions）

- `.github/workflows/desktop.yml`：三平台矩阵，`workflow_dispatch` 手动触发起步（tag→release 后置）。
  流水线：前端 `npm run build` → dist 拷入 `backend/src/main/resources/static/`（镜像 `scripts/build-package.sh`）→ `mvn package` 产 `himate-app.jar` → jlink 全模块运行时（v1 先全量 image；Spring 反射多，jdeps 裁剪易翻车，放后面）→ `npx tauri build` → upload-artifact。
- 签名：v1 不签名——Windows SmartScreen 会提示、macOS Gatekeeper 需右键打开或 `xattr -cr`；公证与证书留阶段 3（Apple Developer $99/年）。

## 阶段 3 —— 打磨（后续另开）

- Tauri updater 自动更新（需签名密钥对）、开机自启、`himate://` 深链、关窗进托盘选项、sidecar 孤儿看护（壳崩溃后子进程自杀）、优雅停机、SearXNG 未部署时的搜索引导文案。

## 测试与验证

- `/runtime/ready` 单测（复用 `RuntimeInfoServiceTest` 的构造方式），mvn 全量绿。
- Rust 侧编译与打包验证交 CI 首跑；本机后续装 rustup 后 `cd desktop && npx tauri dev`（需 `HIMATE_DESKTOP_JAVA` 指向本机 JDK）。

## 边界 / 不做

- 不改前端代码；不动 `~/.himate`；不做自动更新/开机自启/深链（阶段 3）；不卷入并行会话在途改动（`backend/deploy-build/` 等）。
