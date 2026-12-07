# 未 push 代码评审报告（terminal 及其同批改动）

**评审时间**：2026-12-07
**评审范围**：`origin/main..HEAD`，共 **12 个提交**，40 个文件，+2389 / −82 行
**评审方式**：逐提交读 diff + 读落地源码 + npm registry / 仓库既有约定对照
**未能验证的部分（先声明）**：本机 `npm` 与 `mvn` 均不可执行（`sh: 1: npm: Permission denied`），**编译与单测未跑**，报告中的构建结论均为静态阅读推断，标注为「待实测」。

---

## 0. 结论

| 判定 | 项 |
|---|---|
| **不阻塞 push** | 文档类 3 个提交、评审修复类 3 个提交、主题 1 个提交、UI 类 4 个提交 |
| **阻塞 push（建议修完再推）** | **P0-1 终端配色**（10 套主题全部受影响，可能直接崩面板） |
| **建议本次一并修** | P1-1 Origin 开放、P1-2 依赖版本错配、P1-3 退出残留 PTY、P1-5 README 未同步 |

一句话：**终端骨架质量不错（UTF-8 跨包重组、背压、鉴权超时都做到了），但「美观」这条主诉恰好死在配色上**——`oklch()` 直接喂给 xterm，而 xterm 自带色彩解析器不认这个格式。

---

## 1. P0：终端配色把 `oklch()` 直接喂给 xterm

**位置**：`frontend/src/components/Chat/TerminalPanel.tsx:10-19`

```ts
function readTerminalTheme(): Record<string, string> {
  const css = getComputedStyle(document.documentElement)
  const v = (name: string, fallback: string) => css.getPropertyValue(name).trim() || fallback
  return {
    background: v('--color-bg', '#101418'),
    foreground: v('--color-text', '#e6e9ef'),
    cursor: v('--color-primary', '#4a7dff'),
    selectionBackground: v('--color-primary', '#4a7dff') + '55',
  }
}
```

### 1.1 问题一：`oklch()` xterm 不认

`frontend/src/index.css` 的 10 套主题 token **全部是 `oklch()` 语法**（如 `--color-bg: oklch(0.155 0.024 262)`）。`getPropertyValue` 原样返回字符串，没有做任何格式转换。

xterm.js 用的是自有色彩解析器，识别范围是 `#rgb` / `#rrggbb` / `rgb()` / `rgba()` / 具名色，**不支持 CSS Color 4 的 `oklch()`**。

后果二选一，两种都不可接受：
- 若解析器抛错 → `new Terminal({theme})` 直接失败，**整个终端面板打不开**（P0）
- 若静默回退 → 终端是 xterm 默认黑底白字，**10 套主题配色全部失效**（原本要的「美观」归零）

> 注：这一点我在 `docs/plans/2026-12-07-terminal-research-verify.md` 第五节已提前写明「`resolveCssColor` 用 canvas 归一化」，实现未采纳。修法就是那 5 行：把值塞进 `canvas` 的 `fillStyle` 再读回，浏览器会归一化成 `#rrggbb` / `rgba()`。

### 1.2 问题二：`selectionBackground` 是非法色值（确定性 bug，与上一条独立）

```ts
selectionBackground: v('--color-primary', '#4a7dff') + '55'
```

拼接结果是 `oklch(0.63 0.205 262)55` —— 无论 xterm 认不认 oklch，这个字符串都**不是任何合法颜色**。正确做法是先归一化成 `#rrggbb` 再拼 alpha，或直接用主题里现成的 `--color-primary-light`（本身就是 `rgba()` 语义的 token）。

### 1.3 顺带：ANSI 16 色没做，`ls --color` 会跟面板打架

代码第 9 行注释自己写明「ANSI 16 色先用 xterm 默认，逐主题精调属后续打磨」。

`foreground/background` 跟了主题、ANSI 16 色还是 xterm 默认（暗色调色板），结果就是：**亮色主题（浅底）下终端里 `ls --color`、git status 的深蓝/深红几乎看不清**。这是「美观」的主要工时，占设计量一半以上，当前为 0。

**建议**：P0-1 与 1.2 本轮必修（改动 < 10 行）；1.3 可拆到下一轮，但要在提交说明或文档里明确记为「已知不一致」，别让用户以为是 bug。

---

## 2. P1

### P1-1 终端 WS 的 Origin 全放开

**位置**：`backend/.../terminal/TerminalWebSocketConfig.java:44`

```java
registry.addHandler(handler, WS_PATH).setAllowedOrigins("*");
```

注释理由是「端口动态（18089–18098）无法穷举 Origin 白名单」。

**反对**：`Origin` 是浏览器**受控请求头**，`*` 等于关掉「别的页面能不能连我这个本地 shell」这道闸。`LocalOnlyFilter` 管的是**来源 IP**（回环），管不了「回环上的哪一个页面」。

当前实际防线是服务端**首条消息 auth**（校验 JWT）——恶意网页拿不到 `localStorage` 里的 token，所以现阶段不构成可利用漏洞。但：
- 只靠一层兜底，任何一次 auth 逻辑演进（比如以后为了支持 A2A 而放宽）都会直接塌方
- 回环白名单是几行代码的事，成本远低于收益

**改法**：`.setAllowedOriginPatterns("http://127.0.0.1:*", "http://localhost:*")`（Spring 的 patterns 支持端口通配，正好解决"端口动态"这个担忧），开发态再加 `http://localhost:5173`。

### P1-2 依赖版本错配：xterm 5.5.0 配了 6.0 时代的 addon

**位置**：`frontend/package.json`

```json
"@xterm/addon-fit": "^0.11.0",
"@xterm/addon-webgl": "^0.19.0",
"@xterm/xterm": "^5.5.0",
```

npm registry 实证（本次查询）：

| 包 | 装上的版本 | 同批发布的 xterm 主版本 | peer 声明 |
|---|---|---|---|
| `@xterm/xterm` | 5.5.0 | — | — |
| `@xterm/addon-fit` | 0.11.0 | **6.0.0**（gitHead 同 `f447274f`） | **无** |
| `@xterm/addon-webgl` | 0.19.0 | **6.0.0**（gitHead 同 `f447274f`） | **无** |

对照：`addon-fit@0.10.0` / `addon-webgl@0.18.0` 是 5.5.0 同批，且**显式声明** `peerDependencies: {"@xterm/xterm": "^5.0.0"}`。

6.0 那批 addon **不再声明 peerDependencies** → 于是 `npm install` 静默通过，锁文件里也看不到任何 peer 约束（已核对 `package-lock.json`：三处均无 `peerDependencies` 字段）。**这是个静默错配，不会报错，只会在运行时炸**。

`addon-webgl` 会碰 xterm 内部渲染 API，跨主版本使用风险实打实。好的一面是 `TerminalPanel.tsx:65-71` 用 try/catch 包住了，抛异常能兜住（回退 DOM 渲染）。

**改法（二选一）**：
- 降到 5.5.0 同批：`addon-fit@0.10.0` + `addon-webgl@0.18.0`（推荐，与 `research-verify.md` D1 结论一致）
- 或真机实测确认 0.19.0/0.11.0 在 5.5.0 上确实正常，并在 commit/注释里写明「已实测」——但这样每次升 xterm 都要重验，不划算

### P1-3 后端退出时可能残留 PTY 子进程

**位置**：`TerminalWebSocketHandler` 全文

会话生命周期只挂在两个钩子上：`afterConnectionClosed`（WS 断开）和 PTY 自身退出。**没有 `@PreDestroy` 全量回收，也没有会话登记表**。

后果：后端进程被强杀 / Windows 托盘「退出 HiMate」走的路径若未逐一 close WS（`main.rs` 是先 kill 后端再退壳，顺序上大概率不会触发正常 WS 关闭帧），**shell 子进程会变孤儿**并继续持有 cwd 与内存。这正是我在 `PLAN-TERMINAL.md` 审查重点第 4 条点名要防的，实现遗漏了。

**改法**：加一个 `@PreDestroy public void shutdownAll()`，遍历 `sessions` 逐个 `destroy()`。10 行以内。

### P1-4 `terminal` 包零单测

`backend/src/test/java/.../terminal/` **目录不存在**。整个终端后端只有 `AuthFilterTest` 加了 3 行断言。

而其中至少三块是**纯函数、极易测、且最怕回归**的：
- `TerminalSession.resolveShellCommand` / `detectShell`（平台分支 + 自定义路径透传）
- `Utf8Assembler.decode` / `completeBoundary`（跨包截断重组，中文输出全靠它）
- `TerminalSettings` 默认值（默认关是拍板 Q2 的安全前提，被改错等于默认开后门）

仓库约定「push 前必须全量单测通过」，但**没有新测试 ≠ 测试通过**。建议至少补 `Utf8Assembler` 与 `resolveShellCommand` 两组（各 4–6 个用例，半小时量级）。

### P1-5 README 未同步（违反 AGENTS.md 文档约定）

`ARCHITECTURE.md:144-145` 写得很详细（端点、协议、鉴权口径、上限都写了，好评）。但 `README.md` 里搜 `terminal|终端` **只有第 109 行 macOS 安装说明那一条**——能力表和「API 一览」都没加。

AGENTS.md 明确要求：「改动公开行为（接口/配置/目录布局）时同步更新 README 与 ARCHITECTURE 对应段落」。终端新增了 3 个公开端点 + 一个 WS 通道 + 一个设置开关，属于必须同步的范围。

---

## 3. P2

### P2-1 `sessionId` 变化不重建 PTY，注释与实际不符

`TerminalPanel.tsx:47` 的 `useEffect(..., [runId])` 没把 `sessionId` 放进依赖，只更新了 `sessionRef`。所以**切换会话后终端仍停在旧会话的项目目录**，而组件注释写「后端据此把 shell 落在会话归属项目的工作目录」。

如果是刻意「终端跟人不跟会话」，就把注释改对；如果要跟会话，就把 `sessionId` 加进依赖（代价是切会话必掉一次 PTY）。二选一，别让注释骗后来人。

### P2-2 `resize` 参数未校验

`TerminalWebSocketHandler:115`：`bound.terminal.resize(msg.getIntValue("cols"), msg.getIntValue("rows"))`。

前端的 `fit()` 在容器尺寸为 0 时可能算出 0 或负数（面板折叠/隐藏时就是 0），`WinSize(0,0)` 会喂给 `TIOCSWINSZ`。虽不至于崩，但会让 shell 的 `$COLUMNS` 变成 0，`ls` 排版错乱。

**改法**：`if (cols <= 0 || rows <= 0) return;` 一行。

### P2-3 `MAX_SESSIONS` 注释自相矛盾

`TerminalWebSocketHandler:49-50`：

```java
/** 并发终端会话上限：面板场景用不到多个 tab，防 shell 被批量拉起。 */
static final int MAX_SESSIONS = 8;
```

「用不到多个 tab」却设 8 —— 说明这是「一人多窗口观看」（`StreamHub` 那种）的预留。注释跟数值对不上，改注释即可。

### P2-4 面板高度硬编码 300px，无拖拽

`TerminalPanel.css:6` `height: 300px`。`PLAN-TERMINAL.md` 任务 7 写的是「顶部 4px 拖拽条调高，最小 120」。当前实现是固定高度，窄屏（最小窗口 960×640）下终端吃掉近一半高度。

属功能缺口，不算缺陷——但要决定是补还是正式降级（降级就在计划里划掉）。

### P2-5 `exit` 帧的退出码恒为 0

`TerminalSession.java:66`（reader 线程 EOF）与 `:76`（watch 线程 `waitFor`）都会调 `onExit`，而 `notifyExit` 用 `compareAndSet(false, true)` 保证只通知一次。**reader EOF 几乎总是先到**，于是报给前端的 `code` 永远是硬编码的 0。

当前前端只把 `exit` 当「已结束」用、不显示退出码，所以无用户可见影响。属「埋着一个将来会咬人的错」，记一笔。

---

## 4. P3 / 观察项

| # | 项 | 说明 |
|---|---|---|
| P3-1 | 无多 tab、无 Ctrl+F 搜索 | 计划 M2 范围，本次未做，属正常延后 |
| P3-2 | 注释称 webgl 失败「自动用 canvas/dom 渲染」，实际 xterm 5.x 回退的是 **DOM renderer**，不是 canvas（`addon-canvas` 根本没装） | 刷屏场景下性能回退不如预期，注释需改准 |
| P3-3 | `authTimeoutScheduler` 无 `shutdown()` | daemon 线程，随进程退出，无实害；但和 P1-3 一起补 `@PreDestroy` 更整洁 |
| P3-4 | 端口探测段（18089–18098）与 `setAllowedOrigins("*")` 的关系已在 P1-1 给出解法 | — |

---

## 5. 做得好的地方（不改，记录）

1. **`Utf8Assembler` 跨包重组**：PTY 输出按任意字节边界到达，直接 `new String` 会把中文变替换符。这段实现（含 4 字节序列与前 3 字节回溯）逻辑正确，我逐分支验算过，比计划里写的更细。
2. **下行背压**：`ConcurrentWebSocketSessionDecorator(5000ms, 512KB)`，刷屏超缓冲自动断连，堆不会被打爆。
3. **鉴权设计**：首条消息 auth + 5 秒超时强断 + 失败即关 + 总闸校验前置，比我计划里的一次性 ticket 方案更简单，且**不需要改 AuthFilter 的鉴权语义**（只豁免 header 校验）。`AuthFilterTest` 还补了 `/terminal/wsx` 前缀混淆用例，这一笔很到位。
4. **`TERM=xterm-256color` / `COLORTERM=truecolor`**：不设的话 vim/htop 无色，设对了。
5. **主题切换不断 PTY**：只重映射 xterm 配色（`TerminalPanel.tsx:157-161`），会话不中断——体验细节考虑到了。
6. **cwd 复用 `ShellSettings.defaultCwd(sessionId)`**：与本地命令工具同一口径，不另造一套。
7. **`desktop/build-deb.sh` 加 `--himate.db.path` 隔离训练库**：手滑污染生产库的坑堵上了。
8. **SVG 净化两个 P0**（`0337fca`）：超界码点不再 `RangeError` 打炸 render、`&Tab;/&NewLine;` 解码后再被剥字符集，封死 `javascript:` 拼接。这两条是真实可利用面，修得对。

---

## 6. 同批其它提交（非终端）

| 提交 | 评审意见 |
|---|---|
| `479b318` 四套新主题 | token 完整、`THEME_LABEL`/`ACCENT_SWATCH`/`OPTIONS` 三处同步，无遗漏。**但 10 套主题一铺开，恰好把 P0-1 的影响面从 6 套扩到 10 套** |
| `0337fca` SVG 净化 | 见上，P0 修复，无异议 |
| `853fc7c` 后端三则 | `AuthService` 成功即移除限速条目（防无界增长）、`CronController` 入口校验 sessionId 格式、`CronManager` 关停投递池——三条都对，改动极小，风险可控 |
| `1a4ce72` 三小项 | `FileDock` state 与 DOM 存同一钳制值（P2-1 修复正确）；README 补 `/files/**` 匿名可读边界（诚实披露，好评） |
| `3bedbc9` 文档产物卡 | 纯前端派生、零后端改动，设计巧妙（复用已持久化的 `toolCalls` 做原地派生）。**唯一风险**：靠 `/已(创建\|覆盖\|修改)/` 匹配 `tc.output` 文本判定成功——工具输出文案一改就静默失效。建议改为判 `tc.status === 'completed'` + 明确的成功字段，或用常量集中管理该正则 |
| `a3ef83e` 头像换图 | 24KB→75KB（256px PNG），体积翻 3 倍。可接受但可再压（WebP 或 128px 二倍图） |
| `090b6ad` / `19e255a` / `86cff6b` | 纯样式调整，`aria-checked`/`role="switch"` 都补了，可访问性有意识 |
| `0e1a094` / `e7926a8` 文档 | 落档类，无异议 |

---

## 7. 修复优先级清单

| 序 | 项 | 工作量 | 是否阻塞 push |
|---|---|---|---|
| 1 | **P0-1** 配色：canvas 归一化 + `selectionBackground` 合法化 | ~15 分钟 | **是** |
| 2 | **P1-2** 依赖降到 5.5.0 同批（addon-fit 0.10.0 / addon-webgl 0.18.0） | ~10 分钟 | 建议 |
| 3 | **P1-1** Origin 改回环白名单 | ~10 分钟 | 建议 |
| 4 | **P1-3** 加 `@PreDestroy` 回收全部 PTY | ~10 分钟 | 建议 |
| 5 | **P1-5** README 补能力表 + API 一览 | ~15 分钟 | 建议 |
| 6 | P1-4 补 `Utf8Assembler` / `resolveShellCommand` 单测 | ~40 分钟 | 建议 |
| 7 | P2-2 resize 参数校验 | ~2 分钟 | 否 |
| 8 | P2-1 / P2-3 / P3-2 注释与实现对齐 | ~10 分钟 | 否 |
| 9 | ANSI 16 色（美观主线） | ~3–4 小时 | 否，下一轮 |

---

## 8. 必做的验证（本报告未覆盖）

本机 `npm`/`mvn` 无执行权限，以下**全部未验证**，push 前必须补：

1. `cd backend && mvn -q compile` —— Checkstyle 是否通过（新增 4 个类需符合 `checkstyle.xml`）
2. `cd backend && mvn test -DargLine=-Djava.io.tmpdir=<可写目录>` —— 全量单测
3. `cd frontend && npm run build` —— TypeScript 编译（xterm 类型与 `^0.11.0`/`^0.19.0` 是否自洽）
4. **P0-1 实测**：开终端看背景是否真跟主题（若面板打不开即证明 xterm 对 `oklch()` 抛异常）
5. **真机双平台**：Linux deb + Windows msi 各装一次，跑 `vim`/`htop`/`ls --color`/中文输出/IME
6. **孤儿进程**：开终端后直接退出应用，`ps aux | grep -E 'bash|powershell'` 确认无残留（验 P1-3）

> AGENTS.md 明写：「桌面版改动必须本机真实安装实测（CI 只验构建成功，产物内容/安装行为只有装出来才知道）」。终端属桌面形态核心能力，这条不能省。