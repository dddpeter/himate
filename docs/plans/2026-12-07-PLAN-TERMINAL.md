# HiMate 内嵌 Terminal 实现计划（B 方案：pty4j + 后端 WebSocket）

> **面向 AI 代理的工作者：** 必需子技能：使用 subagent-driven-development（推荐）或 executing-plans 逐任务实现此计划。步骤使用复选框（`- [ ]`）语法来跟踪进度。

**目标：** 在 HiMate 主窗口底部提供一个 VS Code 式可折叠终端面板，多 tab、真 PTY、彩色、支持 vim/top 等交互式程序。

**架构：** Java sidecar 用 `org.jetbrains.pty4j:pty4j` 起真 PTY（Windows ConPTY / Unix pty），经 Spring WebSocket 与前端双向转发字节流；前端 `@xterm/xterm` 渲染、WebGL 加速、canvas 回退、主题联动。Tauri 壳**零改动**（页面本身由后端伺服，WS 同源）。

**技术栈：** Java 21 / Spring Boot 3.4.1 / `spring-boot-starter-websocket` / `pty4j 0.13.10`；React 18 / TypeScript / `@xterm/xterm 5.5.0` + addon-fit / addon-webgl / addon-canvas / addon-search。

**规格：** `docs/plans/2026-12-07-terminal-research.md`（架构）、`docs/plans/2026-12-07-terminal-research-verify.md`（实证校核）、`docs/plans/2026-12-07-terminal-open-questions.md`（拍板结论：Q1=B / Q2=A / Q3=A / Q4=A）。执行者三份都读。

---

## 全局约束

- JDK 21 编译；`cd backend && mvn -q compile` 会自动跑 Checkstyle（`backend/checkstyle.xml`），违规即失败。
- 后端单测：`cd backend && mvn test -DargLine=-Djava.io.tmpdir=<可写绝对路径>`（缺这个参数 JUnit `@TempDir` 全挂）。
- 提交中文 conventional commits：`feat(terminal): …` / `fix(terminal): …` / `docs(terminal): …`；一次提交只讲一件事。
- 不提交 `logs/`、`dist/`、`*.log`、`.zcode/`；动手前后都查 `git status`（本仓库常有并行会话）。
- 面板**默认关闭**（Q2=A），`app_config` 键 `tools.terminal.enabled`，默认 `false`。
- PTY **只经前端 WS**，AI 无法驱动（Q3=A）；**不做**会话恢复（Q4=A）。
- xterm 全家锁 **5.x**（xterm 6.0 已发布，但 `addon-canvas` 对 6 只有 beta，Linux WebKitGTK 依赖该回退）。
- 终端输出**不是** AI 行为审计源；`ShellHistoryStore` 的审计语义不变。
- 新增公开端点（WS 路径、ticket 端点、开关端点）必须同步 README「API 一览」。

## 审查重点（Review Focus）

1. **WS 握手鉴权绕过**：`AuthFilter` 只认 `Authorization: Bearer`，浏览器 `new WebSocket()` 无法带自定义头。若为省事把 WS 路径直接加进 `AuthFilter.isExempt` 而不做 ticket 校验，等于**任何本机进程都能开一个全权 shell**。期待行为：无有效一次性 ticket 一律拒绝握手（HTTP 403）。
2. **Origin 伪造**：WS 握手不受 CORS 约束，恶意网页可从用户浏览器发起 `ws://127.0.0.1:port/...`（即使默认 `LocalOnlyFilter` 放行回环）。期待行为：`HandshakeInterceptor` 校验 `Origin`，非自身来源拒绝。
3. **大输出打死 JVM**：`cat` 一个 500MB 文件或 `yes` 无限输出时，无背压的 `session.sendMessage` 会把堆打满。期待行为：用 `ConcurrentWebSocketSessionDecorator` 限缓冲，超限即断开并回收 PTY。
4. **孤儿 shell 泄漏**：WebSocket 断开/页面刷新/应用退出后 PTY 子进程仍活着，累积成僵尸。期待行为：任一路径断开都 `destroy` PTY 并 kill 进程树；`@PreDestroy` 全量回收。
5. **pty4j 原生库解包失败**：pty4j 从 jar 内解压 `native/` 到临时目录，若 `java.io.tmpdir` 不可写（桌面版受限环境）则启动即崩。期待行为：装配失败时降级为「终端不可用」提示，不影响应用其它功能。

---

## 文件结构

### 后端（新增）
| 文件 | 职责 |
|---|---|
| `backend/src/main/java/top/dddpeter/himate/terminal/TerminalSettings.java` | 开关（`tools.terminal.enabled`）与会话上限读写，存 `app_config`，模式照 `ShellSettings` |
| `backend/src/main/java/top/dddpeter/himate/terminal/TerminalTicketStore.java` | 一次性 ticket 签发/消费（内存 `ConcurrentHashMap`，30s TTL，单次有效） |
| `backend/src/main/java/top/dddpeter/himate/terminal/TerminalShells.java` | 把 `ShellSettings.shell()` 配置映射成**交互式** shell argv（一次性命令的 argv 不能复用） |
| `backend/src/main/java/top/dddpeter/himate/terminal/TerminalSession.java` | 单个 PTY 会话：pty4j 进程、读线程、写、resize、关闭 |
| `backend/src/main/java/top/dddpeter/himate/terminal/TerminalSessionRegistry.java` | 会话登记表：上限、空闲回收、全量关闭（`@PreDestroy`） |
| `backend/src/main/java/top/dddpeter/himate/terminal/TerminalWsHandler.java` | `TextWebSocketHandler`：二进制=击键、文本=控制帧（resize/exit） |
| `backend/src/main/java/top/dddpeter/himate/terminal/TerminalWsConfig.java` | `@EnableWebSocket`、注册 handler 与 `HandshakeInterceptor`（ticket + origin） |
| `backend/src/main/java/top/dddpeter/himate/terminal/TerminalController.java` | `GET /tools/terminal/enabled`、`PUT /tools/terminal/enabled`、`POST /tools/terminal/ticket` |

### 后端（修改）
- `backend/pom.xml`：加 `spring-boot-starter-websocket`、`org.jetbrains.pty4j:pty4j:0.13.10`。
- `backend/src/main/java/top/dddpeter/himate/config/AuthFilter.java:79` `isExempt`：新增 WS 路径与 ticket 端点豁免（ticket 端点**不豁免**，它需要 Bearer；只豁免 WS）。
- `README.md`：API 一览 + 能力表加一行。

### 前端（新增）
| 文件 | 职责 |
|---|---|
| `frontend/src/components/Terminal/terminalTheme.ts` | ANSI 16 色（暗/亮两套）+ 从 CSS 变量解析 foreground/background/cursor/selection |
| `frontend/src/components/Terminal/useTerminalSession.ts` | 单 tab 的 xterm 实例 + WS 生命周期、fit 节流、resize 上报 |
| `frontend/src/components/Terminal/TerminalTabs.tsx` | tab 条（新建/关闭/切换） |
| `frontend/src/components/Terminal/TerminalPanel.tsx` | 面板容器：显隐、拖拽调高、开关未启用时的引导文案 |
| `frontend/src/components/Terminal/TerminalPanel.css` | 面板/tab/滚动条样式，全部走现有 CSS token |

### 前端（修改）
- `frontend/package.json`：加 xterm 系依赖。
- `frontend/src/components/Chat/ChatWindow.tsx`：主区底部挂 `TerminalPanel`；`Ctrl+Shift+E` 快捷键。
- `frontend/src/api/client.ts`：加 `getTerminalEnabled` / `setTerminalEnabled` / `newTerminalTicket`。
- `frontend/src/components/Settings/SettingsShellTab.tsx`：「启用内嵌终端」开关。

---

## 任务 1：pty4j 起一个真 PTY（后端基础能力）

**文件：**
- 创建：`backend/src/main/java/top/dddpeter/himate/terminal/TerminalShells.java`
- 创建：`backend/src/main/java/top/dddpeter/himate/terminal/TerminalSession.java`
- 测试：`backend/src/test/java/top/dddpeter/himate/terminal/TerminalShellsTest.java`、`TerminalSessionTest.java`
- 修改：`backend/pom.xml`

- [ ] **步骤 1：pom 加依赖**

在 `<dependencies>` 内加（pty4j 版本来自 Maven Central 实测最新 `0.13.10`）：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-websocket</artifactId>
</dependency>
<dependency>
    <groupId>org.jetbrains.pty4j</groupId>
    <artifactId>pty4j</artifactId>
    <version>0.13.10</version>
</dependency>
```

- [ ] **步骤 2：编写失败的测试（shell 映射）**

`TerminalShellsTest`：断言 `TerminalShells.interactive("powershell")` 在 Windows 返回 `["powershell.exe","-NoLogo","-NoExit"]`，`interactive("bash")` 返回 `["bash","-i","-l"]`，`interactive("auto")` 非空且首元素以 `sh`/`bash`/`powershell`/`cmd` 之一结尾（大小写不敏感）。

- [ ] **步骤 3：运行测试验证失败**

运行：`cd backend && mvn test -Dtest=TerminalShellsTest -DargLine=-Djava.io.tmpdir=$PWD/target`
预期：FAIL，编译错 `cannot find symbol: class TerminalShells`

- [ ] **步骤 4：实现 `TerminalShells`**

签名：`public static String[] interactive(String configured)`；`public static String[] interactive(String configured, String osName)`（包内可见，供测试注入 OS）。
做法：按 `osName` 判定 Windows/其它；Windows 走 `powershell.exe -NoLogo -NoExit` / `cmd.exe /K` / `bash.exe -i -l`，`auto` 依次探测 `powershell.exe` 是否存在（`ShellLocator.realEnv` 的 PATH）；非 Windows 取 `System.getenv("SHELL")`，空则 `/bin/bash`，argv `[shell, "-i", "-l"]`。

- [ ] **步骤 5：运行测试验证通过**

运行：`cd backend && mvn test -Dtest=TerminalShellsTest -DargLine=-Djava.io.tmpdir=$PWD/target`
预期：PASS

- [ ] **步骤 6：编写失败的测试（会话读写）**

`TerminalSessionTest`（Linux/macOS 环境跑，Windows 上用 `cmd /c echo`）：

```java
@Test
void writesInputAndReadsOutput() {
    TerminalSession s = TerminalSession.start(new String[]{"/bin/sh","-i"}, null, Map.of(), 80, 24);
    try {
        s.write("echo himate-pty-ok\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(s.awaitOutputContains("himate-pty-ok", Duration.ofSeconds(5)));
    } finally {
        s.close();
    }
}
```

- [ ] **步骤 7：运行验证失败** —— `mvn test -Dtest=TerminalSessionTest …`，预期 FAIL（类不存在）。

- [ ] **步骤 8：实现 `TerminalSession`**

签名：

```java
final class TerminalSession implements AutoCloseable {
    static TerminalSession start(String[] argv, Path cwd, Map<String,String> env, int cols, int rows);
    void write(byte[] data);                       // 写 PTY stdin
    void resize(int cols, int rows);               // WinSize → setWinSize
    void onOutput(Consumer<byte[]> sink);          // 注册输出消费者（读线程回调）
    boolean awaitOutputContains(String needle, Duration timeout); // 仅测试/诊断用
    boolean alive();
    void close();                                  // destroy 进程 + kill 子进程树
}
```

pty4j 用法：`new PtyProcessBuilder(argv).setEnvironment(env).setDirectory(cwd).setInitialColumns(cols).setInitialRows(rows).setConsole(false).setUseWinConPty(true).start()`。输出读线程用 daemon thread，8KB 缓冲循环 `read`，EOF 即结束并回调 `onExit`。`close()` 需 `process.destroy()` 后 2s 未退再 `destroyForcibly()`。

- [ ] **步骤 9：运行验证通过** —— 同上命令，预期 PASS。

- [ ] **步骤 10：Commit**

```bash
git add backend/pom.xml backend/src/main/java/top/dddpeter/himate/terminal/TerminalShells.java \
        backend/src/main/java/top/dddpeter/himate/terminal/TerminalSession.java \
        backend/src/test/java/top/dddpeter/himate/terminal/
git commit -m "feat(terminal): pty4j 会话封装与交互式 shell 解析"
```

---

## 任务 2：开关与一次性 ticket（鉴权地基）

**文件：**
- 创建：`backend/src/main/java/top/dddpeter/himate/terminal/TerminalSettings.java`
- 创建：`backend/src/main/java/top/dddpeter/himate/terminal/TerminalTicketStore.java`
- 测试：`backend/src/test/java/top/dddpeter/himate/terminal/TerminalTicketStoreTest.java`、`TerminalSettingsTest.java`

- [ ] **步骤 1：写失败测试（ticket）** —— 断言：`issue()` 返回非空 32+ 字符；`consume(id)` 首次返回 `true`、第二次返回 `false`；构造时注入可调时钟，签发后 31s 再 `consume` 返回 `false`。

- [ ] **步骤 2：运行验证失败** —— `mvn test -Dtest=TerminalTicketStoreTest …`，预期 FAIL（类不存在）。

- [ ] **步骤 3：实现 `TerminalTicketStore`**

签名：`String issue()`、`boolean consume(String ticket)`、`int pending()`（诊断）。存储 `ConcurrentHashMap<String, Instant>`；`issue` 用 `UUID.randomUUID()` + 无连字符；`consume` 移除并比对过期；`Clock` 由包内构造注入（默认 `Clock.systemUTC()`），TTL 30 秒常量 `TTL_SECONDS = 30`。每次 `issue`/`consume` 顺手清理过期项（防无界增长，照 `AuthService` 的 `failures.remove` 先例）。

- [ ] **步骤 4：运行验证通过**。

- [ ] **步骤 5：写失败测试（设置）** —— 断言：新建 `TerminalSettings` 默认 `enabled()==false`；`setEnabled(true)` 后 `enabled()` 为真且 `SessionMetaStore` 的 `app_config` 里 `tools.terminal.enabled` 为 `"true"`；`maxSessions()` 默认 4。

- [ ] **步骤 6：运行验证失败**。

- [ ] **步骤 7：实现 `TerminalSettings`**

照 `ShellSettings`（`backend/.../tools/ShellSettings.java`）的读法：常量 `KEY_ENABLED = "tools.terminal.enabled"`、`KEY_MAX = "tools.terminal.max-sessions"`；`volatile boolean` + `volatile int` 缓存；`persist` 复用其写法（`SessionMetaStore` 的 KV 方法——实现前先用 `grep` 确认 `ShellSettings` 里 `persist`/`readStored` 调用的确切方法名，保持一致）。

- [ ] **步骤 8：运行验证通过**。

- [ ] **步骤 9：Commit**

```bash
git commit -m "feat(terminal): 终端开关与一次性握手 ticket"
```

---

## 任务 3：WebSocket 握手校验（ticket + Origin + 开关）

**文件：**
- 创建：`backend/src/main/java/top/dddpeter/himate/terminal/TerminalWsConfig.java`
- 修改：`backend/src/main/java/top/dddpeter/himate/config/AuthFilter.java:78-83`
- 测试：`backend/src/test/java/top/dddpeter/himate/terminal/TerminalHandshakeInterceptorTest.java`、`backend/src/test/java/top/dddpeter/himate/config/AuthFilterTest.java`（若无则新建）

- [ ] **步骤 1：写失败测试（拦截器）**

```java
@Test void rejectsWithoutTicket()            // ticket 参数缺失 → beforeHandshake false
@Test void rejectsUsedTicket()               // 同一 ticket 第二次 → false
@Test void rejectsForeignOrigin()            // Origin: https://evil.example → false
@Test void acceptsLoopbackOriginWithTicket() // Origin: http://127.0.0.1:18089 + 有效 ticket → true
@Test void rejectsWhenSwitchOff()            // TerminalSettings.enabled()==false → false
```

- [ ] **步骤 2：运行验证失败**。

- [ ] **步骤 3：实现 `TerminalHandshakeInterceptor`**（`implements HandshakeInterceptor`）

签名：`boolean beforeHandshake(ServerHttpRequest, ServerHttpResponse, WebSocketHandler, Map<String,Object> attributes)`。
做法：从 query 取 `ticket` → `ticketStore.consume`；取 `Origin` 头，允许的三种形态：`http://127.0.0.1:<port>`、`http://localhost:<port>`、`http://localhost:5173`（vite dev），端口不限但 host 必须回环字面量；`TerminalSettings.enabled()` 为假直接拒。全部通过时把 `attributes.put("terminal.sessionId", UUID)` 供 handler 用。

- [ ] **步骤 4：运行验证通过**。

- [ ] **步骤 5：写失败测试（AuthFilter 豁免）**

```java
@Test void wsPathIsExemptSoTicketGuardRuns()   // isExempt("/api/v1/himate/terminal/ws") == true
@Test void ticketEndpointIsNotExempt()          // isExempt("/api/v1/himate/terminal/ticket") == false
```

- [ ] **步骤 6：运行验证失败**。

- [ ] **步骤 7：改 `AuthFilter.isExempt`**

新增常量 `static final String TERMINAL_WS_PATH = "/api/v1/himate/terminal/ws";`，在返回表达式中加 `|| TERMINAL_WS_PATH.equals(uri)`。类注释「豁免白名单」补第四条：WS 握手由 `TerminalHandshakeInterceptor` 的 ticket+Origin 校验接管。**注意**：这是刻意豁免，评审时必须解释清楚为什么不做 Bearer（浏览器 WS 无法带头）。

- [ ] **步骤 8：运行验证通过**。

- [ ] **步骤 9：实现 `TerminalWsConfig`**

`@Configuration @EnableWebSocket`；`registerWebSocketHandlers` 注册 `new TerminalWsHandler(...)` 到 `TERMINAL_WS_PATH`，`.addInterceptors(interceptor)`，`.setAllowedOriginPatterns("http://127.0.0.1:*","http://localhost:*")`。

- [ ] **步骤 10：Commit** —— `git commit -m "feat(terminal): WS 握手 ticket/Origin 校验与鉴权豁免"`

---

## 任务 4：会话登记表与 WS 数据面

**文件：**
- 创建：`backend/.../terminal/TerminalSessionRegistry.java`、`TerminalWsHandler.java`
- 测试：`backend/.../terminal/TerminalSessionRegistryTest.java`

- [ ] **步骤 1：写失败测试（上限与回收）** —— 注册 5 个会话（上限 4）时第 5 个抛 `IllegalStateException`；`close(id)` 后计数减一且 `pty.close()` 被调用；空闲超时（注入时钟 + `evictIdle(30min)`）后会话被关；`shutdown()` 后表为空。

- [ ] **步骤 2：运行验证失败**。

- [ ] **步骤 3：实现 `TerminalSessionRegistry`**

签名：`String open(String termId, String[] argv, Path cwd, int cols, int rows)`、`void close(String termId)`、`int size()`、`void evictIdle(Duration)`、`@PreDestroy void shutdown()`。内部 `ConcurrentHashMap<String, Entry>`，`Entry` 含 `TerminalSession` + `lastActive`（`AtomicReference<Instant>`）。

- [ ] **步骤 4：运行验证通过**。

- [ ] **步骤 5：实现 `TerminalWsHandler`**

`extends TextWebSocketHandler`。要点（每条都是硬要求）：
1. `afterConnectionEstablished`：读 `attributes` 里的 sessionId；`registry.open(...)`（cols/rows 用 `TerminalSession` 默认 80×24，首个 `resize` 帧会纠正）；注入 shell argv 来自 `TerminalShells.interactive(settings.shell())`，env 来自 `SubprocessEnv.forShell`（与 `ShellTools` 同一环境装配，避免"桌面版里 PATH 不对"）。
2. **输出**：`session.onOutput(bytes -> sendBinary(decorated, bytes))`；`decorated = new ConcurrentWebSocketSessionDecorator(session, 10_000, 512 * 1024)`——超缓冲自动断连（审查重点 3）。
3. **输入**：`handleBinaryMessage` → `session.write(payload)`。
4. **控制帧**：`handleTextMessage` 解析 `{"type":"resize","cols":N,"rows":N}` → `session.resize`；`{"type":"close"}` → 关闭；非法 JSON 忽略并 debug 日志。
5. `afterConnectionClosed` / `handleTransportError`：`registry.close(termId)`，任何异常不吞栈。
6. PTY EOF（进程退出）：发一帧文本 `{"type":"exit","code":N}`，随后关闭 WS。

- [ ] **步骤 6：Commit** —— `git commit -m "feat(terminal): PTY 会话登记与 WS 二进制数据面"`

---

## 任务 5：HTTP 端点（开关 + ticket）

**文件：**
- 创建：`backend/.../terminal/TerminalController.java`
- 测试：`backend/.../terminal/TerminalControllerTest.java`

- [ ] **步骤 1：写失败测试**

`GET /api/v1/himate/tools/terminal/enabled` → `{"enabled":false,"maxSessions":4}`；`PUT` body `{"enabled":true}` → `{"ok":true,"enabled":true}` 且再次 GET 为 true；开关关闭时 `POST /api/v1/himate/terminal/ticket` → HTTP 409 + `{"ok":false,"error":"终端未启用"}`；开启时返回 `{"ok":true,"ticket":"…","ttlSeconds":30}`。

- [ ] **步骤 2：运行验证失败**。

- [ ] **步骤 3：实现 `TerminalController`**

`@RestController @RequestMapping("/api/v1/himate")`；三端点方法名 `enabled()` / `setEnabled(@RequestBody Map)` / `ticket()`；返回 `Map`（与 `ShellController` 风格一致，不引入新 DTO）。

- [ ] **步骤 4：运行验证通过**。

- [ ] **步骤 5：Commit** —— `git commit -m "feat(terminal): 终端开关与 ticket 端点"`

---

## 任务 6：前端 xterm 主题（ANSI 16 色）

**文件：**
- 创建：`frontend/src/components/Terminal/terminalTheme.ts`
- 修改：`frontend/package.json`

- [ ] **步骤 1：装依赖**

`cd frontend && npm i @xterm/xterm@5.5.0 @xterm/addon-fit@0.10.0 @xterm/addon-webgl@0.18.0 @xterm/addon-canvas@0.7.0 @xterm/addon-search@0.15.0`
装完执行 `npm ls @xterm/xterm` 与 `npm view @xterm/addon-search@0.15.0 peerDependencies` 核对 peer 是否 `^5.0.0`；若 search 0.15.0 的 peer 指向 6，降一档到 `0.14.0` 并在 commit message 里记明原因。

- [ ] **步骤 2：实现 `terminalTheme.ts`**

导出：
```ts
export interface XtermTheme { background:string; foreground:string; cursor:string; selectionBackground:string; black:string; /* …共 16 色 */ }
export function buildTerminalTheme(isDark: boolean): XtermTheme
export function resolveCssColor(varName: string): string   // CSS 变量 → 具体色值
```
`resolveCssColor` 用 canvas 归一化（`index.css` 的 token 是 `oklch()`，xterm 的色彩解析器不保证认）：

```ts
const ctx = document.createElement('canvas').getContext('2d')!;
ctx.fillStyle = getComputedStyle(document.documentElement).getPropertyValue(varName).trim() || '#000';
return ctx.fillStyle as string;  // 浏览器归一化成 #rrggbb / rgba()
```
配色映射：`background←--color-bg`、`foreground←--color-text`、`cursor←--color-primary`、`selectionBackground←--color-primary-light`；ANSI 16 色用**两套固定表**（暗/亮各一，`isDark` 决定），不随 10 套主题逐套定制——10 套主题的色系差异由 background/foreground/cursor 承载即可（记为本计划决定，不写进"用户同意"）。

- [ ] **步骤 3：验证** —— `cd frontend && npm run build`，预期 PASS。

- [ ] **步骤 4：Commit** —— `git commit -m "feat(terminal): xterm 主题与 ANSI 配色映射"`

---

## 任务 7：单 tab 终端组件

**文件：**
- 创建：`frontend/src/components/Terminal/useTerminalSession.ts`
- 创建：`frontend/src/components/Terminal/TerminalPanel.tsx`、`TerminalPanel.css`

- [ ] **步骤 1：实现 `useTerminalSession`**

签名：`function useTerminalSession(container: RefObject<HTMLDivElement>, opts: { enabled: boolean }): { status: 'idle'|'connecting'|'ready'|'closed'|'error'; error?: string; term: Terminal | null }`。
要点：
1. 先 `newTerminalTicket()`（`client.ts` 的 axios 实例自带 Bearer），再拼 `ws(s)://${location.host}/api/v1/himate/terminal/ws?ticket=${t}`。
2. `term = new Terminal({ fontFamily: "ui-monospace, 'Cascadia Code', Consolas, 'Noto Sans Mono CJK SC', monospace", fontSize: 13, scrollback: 3000, theme: buildTerminalTheme(isDark), cursorBlink: true, allowProposedApi: true })`。
3. addon：`fit` 必装；`webgl` 装失败（无 WebGL2）时 `catch` 后装 `canvas`；`search` 挂上供 Ctrl+F。
4. 数据：`ws.binaryType='arraybuffer'`；`ws.onmessage` 里 `ArrayBuffer` → `term.write(new Uint8Array(buf))`（**不转字符串**）；`term.onData(d => ws.send(d))`（xterm 给的是 string，`ws.send` 直接发文本帧；后端 handler 用 `handleTextMessage` 之外还要接 `handleBinaryMessage`，这里统一走**文本帧发输入**，后端两个 handler 都实现以兼容 IME）。
5. resize：`ResizeObserver` + 100ms debounce → `fit()` → 发 `{"type":"resize",cols,rows}`；面板从隐藏转显示时**手动补一次** `fit()`（隐藏容器量到 0，经典坑）。
6. 卸载：`term.dispose()`、`ws.close()`。

- [ ] **步骤 2：实现 `TerminalPanel`（先单 tab）**

显隐与高度：`height` 存 `useState`（默认 280，最小 120），顶部 4px 拖拽条 `onPointerDown` 起 `pointermove` 调整，写回 style。未启用时渲染引导文案「内嵌终端未启用 · 去设置开启」，不建 WS。

- [ ] **步骤 3：验证** —— `npm run build` PASS；`npm run dev` 手测：能出提示符、`ls --color` 有颜色、`vim` 能进。

- [ ] **步骤 4：Commit** —— `git commit -m "feat(terminal): 单 tab 终端面板与 WS 会话"`

---

## 任务 8：多 tab + 快捷键 + 搜索

**文件：**
- 创建：`frontend/src/components/Terminal/TerminalTabs.tsx`
- 修改：`frontend/src/components/Terminal/TerminalPanel.tsx`、`frontend/src/components/Chat/ChatWindow.tsx`

- [ ] **步骤 1：`TerminalTabs`** —— props `{ tabs: {id,title}[], activeId, onSelect, onClose, onNew }`；`＋` 新建（新 tab 标题 `终端 N`），每个 tab 尾部 `×` 关闭。**切 tab 用 CSS 隐藏（`display:none`），不销毁实例**；关闭才 `ws.close()` + `term.dispose()`。

- [ ] **步骤 2：挂进 `ChatWindow`** —— 主区列内、`InputArea` 之后渲染 `<TerminalPanel />`；顶部工具条加一个终端图标按钮切换。快捷键：`useEffect` 监听 `keydown`，`ctrlKey && shiftKey && e.key.toLowerCase()==='e'` → 切换并 `preventDefault`。`` Ctrl+` `` 作为备选要真机实测（WebView2 可能截走），实测不通过就只保留 `Ctrl+Shift+E`。

- [ ] **步骤 3：Ctrl+F 搜索** —— tab 面板聚焦时拦截 `ctrl+f` → 打开一个内联搜索条（`addon-search` 的 `findNext/findPrevious`），`Esc` 关闭。

- [ ] **步骤 4：验证** —— `npm run build` PASS；手测三 tab 并跑 `yes | head -100000`，切 tab 回来屏幕不丢、UI 不卡（WebGL 生效时 CPU 应明显低于 canvas）。

- [ ] **步骤 5：Commit** —— `git commit -m "feat(terminal): 多 tab、快捷键与面板内搜索"`

---

## 任务 9：设置开关接线

**文件：**
- 修改：`frontend/src/api/client.ts`、`frontend/src/components/Settings/SettingsShellTab.tsx`

- [ ] **步骤 1：`client.ts` 三函数** —— `getTerminalEnabled(): Promise<{enabled:boolean;maxSessions:number}>`、`setTerminalEnabled(enabled:boolean)`、`newTerminalTicket(): Promise<{ok:boolean;ticket:string;ttlSeconds:number}>`。

- [ ] **步骤 2：设置项** —— 在「本地工具」页加一张卡片：标题「内嵌终端」，副文案「开启后主窗口底部出现终端面板。终端是你本人的交互式 shell，不受 AI 命令确认链保护。」，一个开关，写回后立即刷新 `TerminalPanel`（挂 `window` 事件或在 `uiStore` 加一个 `terminalEnabled` 字段并轮询同一 GET）。

- [ ] **步骤 3：验证** —— 关闭时面板入口隐藏且 GET 返回 false；开启后需**重连**（拆旧 WS）才可用。

- [ ] **步骤 4：Commit** —— `git commit -m "feat(terminal): 设置页开关接线"`

---

## 任务 10：文档与真机验收

**文件：**
- 修改：`README.md`、`ARCHITECTURE.md`（若含能力清单）

- [ ] **步骤 1：README** —— 能力表加一行「内嵌终端 | pty4j 真 PTY + xterm.js 渲染，多 tab、主题联动、默认关闭 | pty4j（内嵌）」；API 一览加三条（`GET/PUT /tools/terminal/enabled`、`POST /terminal/ticket`、`WS /terminal/ws`）；快速开始里注明「终端默认关闭，设置 → 本地工具 开启」。
- [ ] **步骤 2：边界声明** —— 在 README「本地命令」段落后补一句：终端输出**不是** AI 行为审计源，AI 发起的命令仍走 `ShellTools` + `ShellGuard` + 确认链。
- [ ] **步骤 3：真机验收（必做，不可用 CI 绿灯替代）**
  1. Linux：`bash desktop/build-deb.sh` → 装 deb → 起应用 → 开终端 → 跑 `vim`、`htop`、`ls --color`、中文输出、IME 输入。
  2. Windows：`npx tauri build --bundles msi` → 装 msi → 同上 + PowerShell 中文编码。
  3. 大输出：`yes | head -500000`（UI 不卡、内存不爆）；断开 WS（拔网线语义：杀应用窗口）后 `ps` 确认无孤儿 shell。
- [ ] **步骤 4：Commit** —— `git commit -m "docs(terminal): README/API 与终端边界说明"`

---

## 依赖与顺序

任务 1→2→3→4→5 严格串行（每步都依赖前者接口）；任务 6 可与 1–5 并行；任务 7 依赖 3+6；任务 8 依赖 7；任务 9 依赖 5+7；任务 10 最后。

## 工时

| 任务 | 估 |
|---|---|
| 1 pty4j 会话 | 3–4 h |
| 2 开关 + ticket | 1.5 h |
| 3 握手校验 | 2 h |
| 4 登记表 + WS | 3 h |
| 5 端点 | 1 h |
| 6 主题 | 2–3 h |
| 7 单 tab | 3–4 h |
| 8 多 tab | 3 h |
| 9 设置 | 1.5 h |
| 10 文档 + 双平台真机 | 4–6 h |

估算依据：同类模块（`ShellTools` 全链 + `ShellController`）历史上约 1.5 天量级；此处按任务拆解并计入真机返工。**不含**首次 `cargo`/`npm` 依赖下载与 pty4j 原生库问题的排查时间。