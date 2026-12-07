# HiMate 内嵌 Terminal · 待拍板问题清单

> 用途：M1 动手前需要 Peter 定的问题，逐条可勾选。答完本清单即视为 M1 设计获批。
> 相关文档：`2026-12-07-terminal-research.md`（架构调研）、`2026-12-07-terminal-research-verify.md`（实证校核）
> 建立时间：2026-12-07 ｜ 状态：**已回填（2026-12-07 Peter 拍板，改走 B 方案：pty4j + 后端 WS）**

---

> **【B 方案重估标注】** 架构已定为 pty4j + 后端 WebSocket（壳零改动、页面无需 Tauri IPC）。重估结论：
> - Q1：安全隔离论据（独立窗口隔离 capability）随 Rust 方案作废 → **改选 B（主窗口底部折叠面板）**。
> - Q2：**A 默认关**，采纳（设置 →「启用内嵌终端」开关，沿用 ShellSettings 存储模式）。
> - Q3：**A 只给人用**，采纳；B 方案天然满足（PTY 仅经前端 WS，AI 走现有 ShellTools 确认链）。
> - Q4：**A 不做会话恢复**，采纳。
> - D1 成立（锁 xterm 5.5.x）；**D2 作废**（不用 tauri-pty）；**D3 作废**（WS 终端三形态均可用，无需动态 import）；D4–D8 仍适用。
> - 工时表 §四为 Rust 方案口径；B 方案 M1 无 capability/remote.urls 工作量，维持约 1 天。

## 一、必须由你决定（答案会改变要建的东西）

### Q1 终端入口形态？

- **A. 独立窗口**（Tauri 新 webview/window，`capabilities/terminal.json` 只授权该 label）
- **B. 主窗口底部折叠面板**（VS Code 式，拖拽调高）
- **C. 两者都要**（面板为主，可弹出独立窗口）

**我的建议：A。**
理由（两条实证）：① 主窗口页面是后端远程序服的内容（`main.rs:220` navigate 到 `http://127.0.0.1:{port}/`），PTY 授权给 `main` 等于把全权 shell 挂到跑模型生成内容的同一个 webview 上；独立窗口把攻击面隔离在另一个 label。② capability 的 `remote.urls` 通配只需给终端窗口配，主窗口维持现状零改动。

**影响**：A 需多写窗口创建/生命周期（约 +0.5 天）；B 省这一步但安全面收不住。
**你的选择**：`________`

---

### Q2 内嵌终端默认开还是默认关？

- **A. 默认关**，设置 →「启用内嵌终端」打开后生效（复用 `ShellSettings` 的 SQLite 存储与开关模式）
- **B. 默认开**，随桌面版立即可用

**我的建议：A。**
理由：新增一条绕过 `ShellGuard` 的全权通道，默认关闭符合本仓库「三层安全门 + 显式开启」的既有口径（`ShellTools.java` 总闸即此形态）。

**影响**：A 多写一个开关项与状态透出（约 +2 小时）；B 少写但风险敞口默认打开。
**你的选择**：`________`

---

### Q3 终端给谁用？

- **A. 只给人用**（用户亲手敲；AI 无法驱动该 PTY）
- **B. 人也用、AI 也能用**（模型可向同一 PTY 写命令）

**我的建议：A（一期）。**
理由：若允许模型写 PTY，等于给模型开了一条绕过 `ShellGuard` 黑名单、绕过 HITL 确认链、绕过 `ShellHistoryStore` 审计的后门——这会直接推翻现有安全模型。若二期确有需求，应做成「AI 经工具层 → 走现有确认链 → 投递到指定 PTY」而非直连。

**影响**：A 无额外成本；B 需要重做威胁模型并新增审计通道（周级）。
**你的选择**：`________`

---

### Q4 首期是否要「会话恢复」（关掉应用后 tab 与屏幕内容恢复）？

- **A. 不要**，一期只做活会话
- **B. 要**，用 `@xterm/addon-serialize` 存 scrollback 快照

**我的建议：A。**
理由：恢复的是「屏幕字符」而非进程状态，恢复后 shell 是新进程，容易让用户误以为命令还在跑；且原文也把它列为二期可选。收益低、误读风险高。

**你的选择**：`________`

---

## 二、我已定（次要项，不改要建的东西；如不同意直接说，我改）

| # | 决定 | 依据 |
|---|---|---|
| D1 | 锁 `@xterm/xterm@5.5.x` + `addon-canvas@0.7.0`，**不升 6.0** | canvas addon 对 6.0 只有 beta，而 Linux WebKitGTK 最依赖这个回退 |
| D2 | PTY 走 `tauri-plugin-pty`（最新 `tauri-pty@0.3.1`），不自写 `portable-pty` | 低频但持续维护（2026-01/06/07 各一版），API 面小；降级预案保留 |
| D3 | `@tauri-apps/api` / `tauri-pty` 用**动态 import**，非 Tauri 环境降级为「桌面版可用」提示 | 同一份 SPA 跑浏览器 dev(5173)、浏览器直连(18089)、Tauri 三种形态，不能打崩 `npm run build` |
| D4 | shell 选择沿用现有 `ShellSettings.shell()` 配置（auto/bash/powershell/cmd） | 与 `ShellLocator` 口径一致，不另造一套 |
| D5 | 新 tab 默认 cwd = 当前会话项目工作目录，无项目时 `~/.himate` | 复用 `ShellSettings.resolveCwd` 语义，避免落在系统目录 |
| D6 | 关闭 tab / 退出应用强杀全部 PTY | 防孤儿 shell（原文 §6.3） |
| D7 | 明确写入 README/ARCHITECTURE：终端输出**不是** AI 行为审计源 | 与 `ShellHistoryStore` 审计边界区分 |
| D8 | 快捷键首选 `Ctrl+Shift+E`，`` Ctrl+` `` 作备选 | WebView2 里 `` Ctrl+` `` 未必到得了 JS，需真机实测后定 |

---

## 三、依赖你的答案才能开工的已知项（不属于问题，属提醒）

1. **remote capability 是本仓库新面**：`capabilities/default.json` 现只有 `core:default`、无 `remote` 段，若 Q1 选 A 则新文件独立配；选 B 则必须给 `main` 加 `remote.urls`——这会顺带把 core IPC 开给主窗口，是需要你在知情下接受的后果。
2. **端口是动态的**（18089 顺延 10 次），capability 的 URLPattern 写法必须真机验证，不能照抄官方示例。
3. **ANSI 16 色 × 5 主题**是本功能美观的主要工时（`index.css` 现有 token 无 ANSI 对应项），占设计量一半以上。

---

## 四、工时（含上述影响）

| 阶段 | 条件 | 工时 |
|---|---|---|
| M1 单窗口/tab 打通 + capability + 主题联动 | Q1=A、Q2=A | 1.5–2 天 |
| M2 多 tab、快捷键、搜索、链接、canvas 回退 | — | 1–1.5 天 |
| M3 打磨 + Linux 实测 | — | 0.5–1 天 |
| 验收 Windows/Linux 真机装包 | — | 半天 |

估算依据：本次源码与 npm registry 实证核对后的修正值；不含因 Q1=A 追加的窗口生命周期（已计入 M1 上限）。

---

## 回填区（Peter 填完发我即可）

```
Q1 = B（底部面板，B 方案重估后改选）   Q2 = A   Q3 = A   Q4 = A
D1–D8 有异议的：无（D2/D3 随 B 方案作废）
其它要加的：无
```