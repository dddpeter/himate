# Terminal 调研校核（对 2026-12-07-terminal-research.md 的实证核查）

> 核查方式：读仓库源码 + npm registry / Tauri 官方文档实证。结论：**架构方向（Rust PTY + xterm.js）成立，可照走**；但原文有三处判断与实测不符，其中 §1 那条是**必须改架构细节的硬阻塞**，不修则 M1 第一天就卡死在 invoke 权限上。
>
> **【2026-12-07 复核标注·已拍板】** 本文档结论经第二会话逐条源码/npm 复核：仓库事实主张全部属实；但本文档针对的是 Rust tauri-plugin-pty 方案，而项目**已拍板改走 B 方案（pty4j + 后端 WS）**——§1「硬阻塞」恰是改方案的依据，对 B 方案不构成阻塞。修正两处：① §5 主题数量实为 **10 套**（暗 5 + 亮 5，`index.css` 10 个主题块、`themeStore.ts:6-12`），非「暗×3、亮×2」，ANSI 16 色工时相应翻倍；② §3 webgl@0.19.0 peer 实测仍为 `^5.0.0`，配 xterm 5.5.0 可用。B 方案下 §4 双形态降级基本不需要（WS 终端三种运行形态均可用），Q1 安全隔离论据消失、建议改选底部面板（B）；Q2 默认关 / Q3 只给人用 / Q4 不做会话恢复采纳。详见 `2026-12-07-terminal-open-questions.md` 的回填。

## 一、硬阻塞：HiMate 的页面就是「远程 URL」，原文判断反了

**原文 §6.1** 写「Tauri 默认远程内容不可访问，HiMate 无远程页面，风险低」。
**实测**：HiMate 没有本地页面。`desktop/src-tauri/src/main.rs:155` 先建隐藏窗口加载兜底页，`:217-220` 就绪后 `window.navigate("http://127.0.0.1:{port}/")` —— 主窗口跑的是**后端 18089 伺服的远程内容**。

Tauri 2 的 capability 有 `local`（默认 `true`）与 `remote`（默认不设）两个维度，含义是「本地应用 URL 走 local，其他 URL 必须显式列在 `remote.urls` 里才能拿到 IPC」。当前 `desktop/src-tauri/capabilities/default.json` 只有 `core:default`、无 `remote` 段 —— 意味着**现在页面连 core IPC 都用不了**（也正因为页面从不 invoke，这条一直没暴露）。

后果与必做项：
1. 新 capability 必须写 `"remote": { "urls": [...] }`，否则 `invoke`/`Channel` 一律 permission denied。
2. 端口是**动态的**：`main.rs:23` `FIXED_PORT=18089`，`:26` 顺延 10 次（18089–18098）。URLPattern 需匹配整个段（如 `http://127.0.0.1:*`），写法要在真机验证，不要照抄文档示例。
3. 开发态前端跑 vite dev server（`frontend/vite.config.ts:10` port 5173），也与「本地 URL」无关；开发态要么把 5173 一并加进 remote.urls，要么终端面板在非 Tauri 环境降级（见第四节）。
4. `tauri.conf.json:12` `withGlobalTauri: false` —— 前端必须用 npm 包（`@tauri-apps/api` + `tauri-pty`），不能指望 `window.__TAURI__`。

## 二、威胁模型要升级：远程页面 + PTY = 渲染层漏洞直达本机 shell

原文把风险定在「IPC 面收敛 / cwd / 退出清理」，这层没错，但漏了本仓库特有的注入面：

- 点 X 最小化到托盘后，**后端继续监听**；页面内容由 Java 后端伺服，其中包含**模型生成内容**（Markdown、`DiagramBlock.tsx` 的 mermaid/SVG 渲染）。
- 只要页面里出现一处可执行脚本的渲染缺口，攻击者拿到的不是「AI 命令执行」（那条有 `ShellGuard` 黑名单 + 确认链），而是**绕过全部安全门的全权 PTY**。
- 对比现有面：`ShellTools` 有三层门 + 审计（`ShellHistoryStore`），`AuthFilter` 只认 Bearer token。PTY 这条路把"最少两层防护"降成"一层 capability"。

建议（成本低，收益大）：
1. **PTY 授权只给专用窗口 label**，不给 `main`：终端用独立 webview（或独立窗口）承载，`capabilities/terminal.json` 只列该 label，主聊天窗口永远拿不到 pty 命令。
2. **能力默认关闭**：设置里加「启用内嵌终端」开关，落 SQLite（沿用 `ShellSettings` 同款存储），关闭时不注册 pty 插件能力面。呼应原文 §6.4 的"二期横幅"，直接做成一期开关更省事。
3. 审计按原文 §3.3 的"能力面上报"做，但明确写进文档：**终端输出不是 AI 行为审计源**（原文已提，保留）。

## 三、版本矩阵：按原文走，但必须锁 xterm 5.x，不要升 6

npm registry 实证（2026-12-07 查）：

| 包 | 最新稳定 | 关键约束 |
|---|---|---|
| `@xterm/xterm` | **6.0.0** | 6 已发布 |
| `@xterm/addon-fit` | 0.11.0 | 与 6 同批发布 |
| `@xterm/addon-webgl` | 0.19.0 | 与 6 同批发布 |
| `@xterm/addon-canvas` | **0.7.0**（peer `@xterm/xterm ^5.0.0`） | 对 xterm 6 只有 `0.8.0-beta` |
| `tauri-pty` | 0.3.1（2026-07-08，依赖 `@tauri-apps/api ^2.11.0`） | — |

推论：
1. **锁 `@xterm/xterm@5.5.x` + `addon-canvas@0.7.0`**（原文 §4 的组合是自洽的）。升 6.0 的唯一代价就是 canvas 回退落到 beta——而 Linux WebKitGTK 环境恰恰最需要这个回退，不要拿 beta 赌。
2. 原文「tauri-plugin-pty 维护活跃度一般」可以修正为「**低频但持续**」：0.1.0(2025-03)→0.1.1(2025-08)→0.2.0/0.2.1(2026-01)→0.3.0(2026-06)→0.3.1(2026-07)，约半年一版，API 面小（spawn/onData/write/kill/resize）。降级为手写 `portable-pty` 的预案保留，但优先级下调。

## 四、前端双形态：必须做环境探测与降级

同一份 SPA 同时跑三处：浏览器 dev（5173）、浏览器直连后端（18089）、Tauri webview。xterm 能渲染但 PTY 只有 Tauri 里有。做法：
1. 一个 `isTauri()` 判定（读 `__TAURI_INTERNALS__` 或尝试 import），非 Tauri 时面板入口隐藏或显示「内嵌终端仅在桌面版可用」。
2. `@tauri-apps/api`、`tauri-pty` 用**动态 import**，避免打进浏览器主包（也避免破坏 `npm run build` 在 CI 的纯 Web 产物）。
3. 原文 §5 的 `Ctrl+\`` 与浏览器/系统快捷键冲突面要实测（WebView2 里 Ctrl+` 未必到得了 JS），备选 `Ctrl+Shift+E`。

## 五、美观：真正的工作量在 ANSI 16 色，不在插件

现有资产够用：`frontend/src/index.css` 已有 5 套主题（暗×3、亮×2）各一套完整 token（`--color-bg/surface/text/border/primary/cyan/role-*/scrollbar-hover/...`），xterm 的 `background/foreground/cursor/selection` 可直映射。

缺口：**ANSI 16 色（black…brightWhite）在 token 体系里完全没有对应项**。需要为每套主题新增 16 色定义（暗底一套、亮底一套，按色相 262 蓝 / 45 暖 / 162 绿分别微调），否则 `ls --color`、git status、PowerShell 输出会与面板配色打架——这是"美观"的主要工时，占总设计量的大头，别再低估。

其余（等宽字体栈、连字、圆角/边框沿用 token、滚动条样式对齐）按原文 §5 执行即可，无需改动。

## 六、工作量修正

| 阶段 | 原文估 | 校核后 | 依据 |
|---|---|---|---|
| M1（Rust 接插件 + capability + 单 tab + fit/webgl + 主题联动） | 1 天 | **1.5–2 天** | 新增 remote capability 打通 + 端口通配验证 + 动态 import 降级 + 16 色映射，四项都不在原估内 |
| M2（多 tab、快捷键、搜索、链接、canvas 回退） | 0.5–1 天 | 1–1.5 天 | 多 tab 常驻实例的内存与隐藏 canvas 补 fit 需要真机调 |
| M3（打磨、会话恢复、Linux 实测） | 0.5–1 天 | 0.5–1 天 | 不变 |
| 验收（Windows/Linux 真机装包） | — | 半天 | 本仓库历史：壳侧改动必带实测返工（见 AGENTS.md 桌面化三坑） |

## 七、拍板清单（M1 之前必须定）

1. 终端入口形态：主窗口底部折叠面板（VS Code 式）还是独立窗口？**建议独立窗口**——同时解决第一节的 remote capability 收敛与第二节的授权面收敛。
2. 终端能力默认开还是默认关？**建议默认关**（设置里开）。
3. 「给人敲」还是「也给 AI 用」？原文默认只给人用；若允许 AI 驱动同一 PTY，等于给模型开了绕过 ShellGuard 的后门，**建议一期只给人用**。