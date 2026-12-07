# HiMate 内嵌 Terminal 功能调研

> 结论先行：**Rust 薄壳加 `tauri-plugin-pty`（portable-pty）管 PTY，前端 `@xterm/xterm` + WebGL 渲染渲染，多 tab 会话**。这是 Terax / tauri-terminal 等同类 Tauri 应用验证过的标准架构，效率与美观都有成熟解法；Java sidecar 不参与终端数据面（只做能力面，见 §3.3）。

## 1. 需求与约束

- HiMate = Tauri 2 薄壳（Rust 仅管 sidecar 生命周期）+ Java Spring Boot sidecar + React 18/Vite 前端；主平台 Windows（WebView2），次 Linux/macOS。
- 现有安全面：ShellTools/ShellGuard/LocalOnlyFilter 管「AI 执行命令」；终端是「用户本人全权 shell」，威胁模型不同（§6）。
- 效率 + 美观兼顾：大输出不卡 UI、延迟低；主题联动、连字、圆角面板等观感要求。

## 2. 候选方案对比

| 方案 | 思路 | 优点 | 缺点 | 结论 |
|---|---|---|---|---|
| A. Rust PTY + xterm.js | `tauri-plugin-pty` 或手写 `portable-pty`，Tauri IPC/Channel 流式转发 | 业界标准（Terax、marc2332/tauri-terminal 均此架构）；延迟低（进程内 channel）；跨平台 ConPTY/Unix PTY 由 wezterm 树内维护的 portable-pty 解决；Rust 壳已有编译链 | Rust 壳加代码（插件则极少）；PTY 数据不过 Java，安全审计点在 Rust | ✅ 推荐 |
| B. Java sidecar PTY（pty4j）+ WebSocket | sidecar 起 PTY，WS 转发 xterm.js | 复用现有 sidecar 与鉴权；逻辑可在 Java 侧审计 | 多一跳网络栈，延迟/背压更差；pty4j 需平台原生库打包（msi/deb 各自带 dll/so）；sidecar 挂了终端也挂；数据面走 HTTP 服务面扩大 | ❌ 数据面不该绕道 Java |
| C. 纯前端（child_process 不可用，Tauri shell 插件无 PTY） | `Command` 直启 shell 无伪终端 | 零依赖 | vim/htop/color 全废，交互式程序行为错乱；Windows 无 ConPTY | ❌ 不达标 |

## 3. 推荐架构（方案 A 细化）

### 3.1 Rust 壳（新增 ~百行级）

- 首选 **`tauri-plugin-pty`**（tnze/tauri-plugin-pty）：`cargo add tauri-plugin-pty` + `npm i tauri-pty`；API 即 spawn/onData/write/kill/resize，与 xterm.js 对接示例齐备。
  - 备选：手写 `portable-pty`（同 crate，tauri-plugin-pty 内部也用它）——当需要深度生命周期控制（按会话注入 env/cwd、shell 白名单）再下沉，首发用插件即可。
- shell 选择：Windows `powershell.exe`（后续可探测 pwsh），Linux/macOS `$SHELL` 兜底 bash。
- 权限：capability 里仅前端窗口可调 pty 命令。

### 3.2 数据流

```
xterm.js onKeyDown → pty.write(bytes) ──► PTY master
PTY slave(子 shell) ─► pty.onData(Uint8Array) ─► term.write()（WebGL canvas）
term.onResize → pty.resize(cols, rows)（TIOCSWINSZ/ConPTY resize）
进程退出 → onData EOF/exit 事件 → tab 标记 exited
```

要点：**二进制直写**（`term.write(Uint8Array)`，不要经字符串转码，UTF-8 由 xterm 内部解码器处理）；高频输出靠 xterm 内部缓冲即可，不要自建队列逐字节喂。

### 3.3 Java sidecar 角色（可选增强，非必需）

数据面不走 Java；但可以把「会话元数据/审计日志」作为能力面上报（如记录终端会话开关事件），保持与 ShellTools 审计一致的观测性。首发可不接。

## 4. 前端选型与效率要点

| 依赖 | 版本 | 用途 |
|---|---|---|
| `@xterm/xterm` | 5.5.0（最新线；6.0 已出） | 终端核心 |
| `@xterm/addon-fit` | 0.11.0 | 容器自适应 |
| `@xterm/addon-webgl` | 0.19.0 | GPU 渲染（主力） |
| `@xterm/addon-canvas` | 0.7.0 | WebGL2 不可用回退 |
| `@xterm/addon-search` | 0.15.0 | 面板内搜索（Ctrl+F） |
| `@xterm/addon-web-links` | 0.11.0 | 链接识别点击 |
| `@xterm/addon-ligatures` | 0.9.0 | 连字（美观，可选） |
| `@xterm/addon-serialize` | 0.13.0 | 会话恢复（可选，二期） |
| `@xterm/addon-unicode11` | 0.8.0 | 宽字符宽度（中文输出对齐） |

效率清单：

1. **WebGL 渲染器**：大流量输出（如 `cat` 大文件、编译日志）GPU 绘制，CPU 占用远低于 DOM/canvas；初始化失败（无 WebGL2）降级 canvas addon。
2. **fit 节流**：ResizeObserver → debounce ~100ms 再 `fit()`；面板从隐藏→显示后手动补一次 fit（隐藏容器测量为 0，经典坑）。
3. **tab 常驻**：每个 tab 一个 `Terminal` 实例，切 tab 用 CSS 隐藏 canvas，**不销毁会话**（Terax 模式）；关闭 tab 才 `pty.kill()` + `term.dispose()`。
4. **scrollback 设 1000–5000 行**；过大只耗内存，xterm 自带截断。
5. **多 tab 并发输出**：各实例独立缓冲，隐藏 tab 的输出继续写入（回来不丢屏）；若担心极端刷屏可对隐藏 tab 降低 write 频率（二期优化，首发不做）。

## 5. UI / 美观设计（贴合现有设计语言）

- **形态**：主窗口底部可折叠终端面板（类 VS Code），拖拽分隔条调高；也可做成右侧 dock 栏入口的全屏 tab。建议首发：底栏 + 多 tab 条（`＋` 新建、每 tab 可关）。
- **主题联动**：xterm `theme` 从 themeStore 取色（foreground/background/cursor/selection/ANSI 16 色）映射到现有 CSS 变量（--color-bg/--color-fg/--color-primary…），`data-theme` 切换时 `term.options.theme = …` 热更新；明暗两套 ANSI 配色表。
- **字体**：等宽栈 `ui-monospace, 'Cascadia Code', Consolas, 'Noto Sans Mono CJK SC', monospace`；可选加载 JetBrains Mono woff2（连字 `=>`、`!=`，配 addon-ligatures），字号跟随全局字号设置。
- **观感细节**：面板圆角/边框用现有 token；光标 blink 可配；选中色半透明品牌色；滚动条样式与主窗口一致。
- **快捷键**：`` Ctrl+` `` 开/关面板、Ctrl+Shift+T 新 tab、Ctrl+F 搜索（要 xterm 精确拦截需 `term.attachCustomKeyEventHandler`）。
- **中文/IME**：xterm 内建 IME 支持 + unicode11 addon，中文输出对齐无问题。

## 6. 安全考量（必须讲清威胁模型）

- ShellGuard/LocalOnlyFilter/ShellTools 管的是 **AI 发起的命令执行**（需确认/黑名单）；终端是 **用户本人** 的交互式 shell，用户本就拥有全权，**不走也不应走 ShellGuard 确认链**。两者并存不冲突，但要在文档里写明边界，避免误把终端输出当 AI 行为审计源。
- 风险点与对策：
  1. **IPC 面收敛**：pty 命令只在自家窗口 capability 开放（Tauri 默认远程内容不可访问，HiMate 无远程页面，风险低）。
  2. **cwd 注入**：新 tab 默认 cwd = 工作区目录，避免落在系统目录。
  3. **退出清理**：窗口关闭/应用退出时 kill 全部 PTY，防止孤儿 shell。
  4. （可选二期）会话开始横幅提示「终端不受 AI 命令确认保护」。

## 7. 工作量与里程碑

| 阶段 | 内容 | 预估 |
|---|---|---|
| M1 | Rust 侧接 tauri-plugin-pty + capability；前端 TerminalPanel 组件（单 tab、fit、webgl、主题联动） | 1 天 |
| M2 | 多 tab 条、快捷键、搜索、链接、canvas 回退 | 0.5–1 天 |
| M3 | 打磨：连字/字体、会话标题（首命令命名 tab）、serialize 会话恢复（可选）、Linux 实测 | 0.5–1 天 |
| 验收 | Windows 真机装包实测（vim/htop/color/中文/IME/大输出），Linux 侧同验 | — |

风险备忘：Tauri webview 中 WebGL 可用性随平台（WebView2 好，WebKitGTK 需较新版本）→ 必须保留 canvas 回退；`tauri-plugin-pty` 维护活跃度一般，若遇阻塞降级为手写 portable-pty（API 面小，成本低）。
