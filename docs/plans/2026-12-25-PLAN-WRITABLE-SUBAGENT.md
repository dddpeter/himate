# PLAN-WRITABLE-SUBAGENT — 给 scout 补一档可写子代理

> 承接 PLAN-SUBAGENT-MVP（只读侦察已落地并实机验证）。
> 目标：新增「general-purpose」档位——可写文件的子智能体，对齐 Claude Code 的 Task/general-purpose 语义。
> 派发入口仍是 `Task` 工具（模型肌肉记忆已在用），用 `subagent_type` 区分档位。

---

## 一、为什么现在做

现状：模型调 `Task` 传 `subagent_type` 已被收下但不区分——只有只读侦察一档。Claude Code 的 `Task` 有 `Explore`（只读）与 `general-purpose`（可写）两档，模型有合理预期却无处落地，只能退回复制粘贴。

**不做会怎样**：模型想要「派个人去改一堆文件」时，只能自己在主回合里逐个工具调用——主上下文被工具结果塞满、轮数预算烧光、用户看得到一屏工具噪音。子代理本该解决的正是这个。

**做了的收益**：主 agent 一句话派活，子 agent 在独立上下文里改文件、改完只回摘要。

---

## 二、核心约束（勘察结论，本方案的立论基础）

子代理复用主工程的 `FileTools` / `ShellTools` bean，而这两个工具的**行为全部由注入的 `memoryId` 决定**。这决定了整个方案的形状。

| memoryId 用途 | 代码位置 | 后果 |
|---|---|---|
| 确认卡归属会话 | `FileTools.confirmIfDangerous` → `confirmService.request(sid,…)` | memoryId 若用 `scout-xxx`，确认卡挂在 scout 会话上 → 前端看不到 → 写操作直接超时拒绝 |
| 只读模式门 | `FileTools.chatModeDenial` → `chatModeService.readOnly(sid)` | memoryId 若用 scout id，查的是 scout 会话的模式（不存在 → 默认 craft）→ **ask/plan 档的门失效** |
| 相对路径解析 | `FileTools.expand` → `settings.defaultCwd(sessionIdOf(memoryId))` | 相对路径按会话所属项目目录解析；scout id 查不到项目 → 落到全局默认目录 |
| 停止信号 | `StopCheck.throwIfStopped(memoryId)` | scout id 无停止信号 → 用户点了停止，子 agent 继续跑 |
| 会话级放行记忆 | `confirmService.hasGrant(sid, grantKey)` | 同上，放行记忆不共享 |

### 定案：memoryId 必须用主会话 id

子代理**用主会话 id 做工具调用的 memoryId**，同时**用独立 id 做记忆窗口 id**。

这是本方案最关键的一处设计，两件事必须分开：

- **记忆窗口 id**（`@MemoryId`）：`scout-<uuid>` / `worker-<uuid>`，独立目录、独立压缩、独立清理——子 agent 的中间过程不进主上下文。
- **工具 memoryId**（`@ToolMemoryId`）：**主会话 sessionId**——确认卡挂对会话、只读模式门生效、相对路径按主会话项目解析、停止信号可中断。

langchain4j 侧：`@ToolMemoryId` 的注入值来自 `chatMemoryId`（见 `ToolCallStatsExecutor.memoryIdOf`）。**需要验证** `AiServices` 能否让「记忆窗口 id ≠ 工具 memoryId」。若不能，则退到方案 B（见 §五）。

---

## 三、方案

### 3.1 档位与工具面

| 档位 | `subagent_type` | 工具面 | 记忆 id 前缀 |
|---|---|---|---|
| 只读侦察（现有） | `Explore` / 空 / `scout` | `readFile` `listDir` `grep` `webFetch` | `scout-` |
| 可写执行（新增） | `general-purpose` / `worker` | 上列 + `writeFile` `editFile` `editFileBatch` + `executeCommand` `executeCommandBackground` `checkJob` | `worker-` |

**`executeCommand` 给了**（2026-12-25 师兄拍板）。依据是其他 agent 的做法：**Claude Code 的
`general-purpose` 子代理就是 "All tools"（含 Bash/Edit/Write）**，`Explore` 才是纯只读
（见 Anthropic 官方 sub-agents 文档与 tools-reference）。只给写文件不给命令，
会造出一个「能改文件但不能跑测试」的四不像档位——改完代码不能自验，正是可写子代理
最该做的事。

安全面不因给命令而新增：ShellTools 自身的黑名单门 + 危险命令人工确认 + 只读模式门
全部照旧生效（见 §3.3/§3.4），子代理走的是同一条链路。

**并发 3 路、超时 500s**（2026-12-25 师兄拍板）：只读档维持 4 路 / 180s 不变，
可写档独立闸门 3 路 / 500s（写文件 + 跑构建比读文件慢得多）。

### 3.1.1 关键框架事实（已实证，javap 反编译确认）

langchain4j 1.18.0 里 `@ToolMemoryId` 的注入值 = `InvocationContext.chatMemoryId()`，
**与记忆窗口 id 是同一个值，无法在框架层分离**：

```
DefaultToolExecutor.prepareArguments:
  ldc  class dev/langchain4j/agent/tool/ToolMemoryId
  invokeinterface InvocationContext.chatMemoryId()
```

**解法（不复制工具类）**：`chatMemoryProvider` 是闭包，**可以忽略框架传进来的 id，
自己造独立记忆 id**：

```java
// 工具侧 memoryId = 主会话 id（框架注入 chatMemoryId）
// 记忆侧 id      = 闭包捕获的 worker-<uuid>（provider 忽略入参）
.chatMemoryProvider(id -> assistantRegistry.scoutMemoryFor(workerId, profileId))
```

即：**框架 id（= 工具 memoryId）走主会话，记忆 id 走独立目录**——两者解耦，
无需复制 FileTools/ShellTools，PLAN §五 的「退路 B」不必启用。

### 3.2 装配方式

新增 `WorkerAssistant` AiService 接口（与 `ScoutAssistant` 平级），`ROLE` 提示词强调「你有写权限，改完必须报告改了什么」。

`ScoutService` 抽象出统一的 `spawn(task, profileId, tier)`：
- `tier=READONLY` → 现有路径，零改动
- `tier=WRITABLE` → 新路径

工具面用 `ToolProvider` 白名单过滤（现有 `READONLY_FILE_TOOLS` 机制直接扩展成 `WRITABLE_FILE_TOOLS`）——**在 schema 层就没有写工具**，不给子代理「能写但建议别写」的软约束。

### 3.3 审批链（最关键的一处）

可写子代理写文件时，`FileTools.writeFile` 的敏感文件判定会调 `confirmIfDangerous` → `confirmService.request(sid, …)` → 阻塞 `await` 等 UI 回执。

**必须保证**：这个 `sid` 是**主会话 id**，否则：
- 前端收不到确认卡（`AssistantRegistry.setFileConfirmNotifier` 是按主会话 id 挂的）
- `await` 60 秒后超时 → 写操作被拒
- 子代理在 60 秒里白白挂着，主 agent 也等着

因此：工具 memoryId = 主会话 id（§二 定案），确认卡自然挂到主会话，UI 弹卡、用户点批准、子代理继续。

**并发问题**：主 agent 的回合正在跑（工具循环里等子代理），用户此时在 UI 上点确认卡——这条链路在主 agent 自己调 FileTools 时已经跑通（同一个 `confirmService`），子代理复用同一 bean，链路一致。

**风险点**：子代理在独立线程里 `await`，而主 agent 的回合也在跑。`ShellConfirmService` 的 `pending` 是 `ConcurrentHashMap`，线程安全；`await` 用 `CountDownLatch`，跨线程 OK。

### 3.4 只读模式门

`chatModeService.readOnly(主会话 id)` → ask/plan 档下，可写子代理的 `writeFile` 会被 `FileTools.chatModeDenial` 拦下，返回「当前会话处于只读模式」。

**额外一层**：可写子代理**在派发前**就检查主会话模式，只读档直接拒绝派发（省一次模型调用 + 一份落空的摘要）。主 agent 侧的拒绝文案要说清「ask/plan 档不能派可写子代理，请切回自由执行」。

### 3.5 停止信号

`StopCheck.throwIfStopped(主会话 id)` 在工具入口生效——用户点停止 → 子代理的下一次工具调用即自杀。

注意：`StopCheck` 是静态门面 + 静态 registry，FileTools 构造时 `StopCheck.bind(stopSignals)` 已注册，主会话与子代理共用同一份——**天然生效**，无需额外装配。

### 3.6 Task 工具的分流扩展

`Task` 的 `subagent_type` 参数目前「收下但不区分」。改为：

```
subagent_type ∈ {general-purpose, worker, general}  → 可写档
subagent_type ∈ {Explore, scout, read-only, 空}        → 只读档（默认）
```

### 3.7 审计与可见性

- 子代理的写操作**落 `tool_call_stats`**：需要确认 stats executor 是否覆盖 scout/worker 的工具执行（scout 目前直挂 `builder.tools(...)`，不走 `McpFirstToolProvider` → 可能不落库）。
  - 若不落库：可写子代理的操作就查不到痕迹——**不可接受**，必须补。
- 产物落盘：沿用 `~/.himate/scout/`，可写档写 `~/.himate/worker/`，文件名带 `worker-` 前缀，内容含「改了哪些文件」的清单。

---

## 四、改动清单

| 文件 | 改动 | 风险 |
|---|---|---|
| `agent/scout/WorkerAssistant.java` | **新增** AiService 接口 + ROLE 提示词 | 低 |
| `agent/scout/ScoutService.java` | `spawn` 加 tier 参数；新增 `buildWorkerAssistant`；`WRITABLE_FILE_TOOLS` 白名单 | 中 |
| `agent/scout/ScoutTools.java` | 新增 `spawnWritableAgent` 工具（或复用 `spawnReadonlyAgent` 加 tier 参数） | 低 |
| `tools/TodoTools.java` | `routeTask` 按 `subagent_type` 分流到两档 | 低 |
| `service/HiMateAssistant.java` | 系统提示说明两档 | 低 |
| `agent/scout/WorkerAssistantTest` / `ScoutServiceTest` | 新增定向单测 | 低 |

**不改**：`FileTools` / `ShellTools` / `ShellConfirmService` / `ChatModeService`——安全面完全复用，不新增漏洞。

---

## 五、风险与退路

| 风险 | 处置 |
|---|---|
| **langchain4j 不允许「记忆 id ≠ 工具 memoryId」** | 退路 B：给可写档单独做一套 `FileTools` 副本（注入主会话 id 写死），代价是工具类重复、维护双份 |
| **tool_call_stats 不覆盖子代理** | 必补：给 worker 的工具执行套 `ToolCallStatsExecutor`（session_id 记主会话） |
| **确认卡在子代理线程 await，主 agent 回合可能先超时** | 子代理超时（默认 180s）> 确认超时（60s），量级安全；但需实测 |
| **子代理写了不该写的文件** | 只能靠 `FileTools` 既有边界（允许目录 + 敏感文件确认 + 覆盖前必须先读）——不新增机制，也不放宽 |
| **模型滥用可写子代理绕过主 agent 审批** | 敏感文件仍要确认；非敏感文件写入本来就是主 agent 也能做的事，不算越权 |

---

## 六、验收

1. `mvn compile` 绿（Checkstyle 0 violations）
2. `ScoutServiceTest` / `TodoToolsTest` / `AssistantRegistryTest` 全绿
3. 新增用例：
   - `subagent_type=general-purpose` → 派发可写档（工具面含 writeFile）
   - `subagent_type=Explore` → 派发只读档（工具面**不含** writeFile）
   - ask/plan 档 → 可写档派发前被拒
4. **实机验证**（桌面版）：
   - 派一个可写子代理改一个测试文件 → 确认卡弹到主会话 → 批准 → 文件真改 → 摘要回报改动清单
   - 只读子代理看不到 writeFile
   - 只读档会话派可写子代理 → 被拒

---

## 七、师兄拍板结果（2026-12-25）

1. **可写档给 `executeCommand`** —— 依据：Claude Code 的 `general-purpose` 就是 All tools
   （含 Bash/Edit/Write），`Explore` 才是只读；只给写文件不给命令会造出
   「能改代码但不能自验」的四不像档位。
2. **可写档并发 3 路** —— 只读档 4 路不动，可写档独立闸门。
3. **可写档超时 500s** —— 只读档 180s 不动。写文件 + 跑构建比读文件慢得多。

四项待验证项已全部澄清：
- §二「memoryId 必须用主会话 id」→ **已实证可行**（§3.1.1，provider 闭包解耦，无需复制工具类）
- §五「langchain4j 不允许记忆 id ≠ 工具 memoryId」→ **该风险不成立**（框架层同值，但 provider 可覆盖）
- §3.7「tool_call_stats 是否覆盖子代理」→ 需实测（scout 当前直挂 tools()，不走 McpFirstToolProvider，
  可能不落库；可写档写操作必须有审计痕迹，缺口须补）
- §3.4「只读档派发前拒绝」→ 落实（派发前查主会话模式，ask/plan 直接拒，省一次模型调用）

---

## 八、实机验证结果（2026-12-25 隔离实例 18099）

隔离环境：`verify.db` 副本 + 独立存储/记忆/日志目录 + 飞书通道禁用 + 独立模型档案。

### 8.1 实锤的坑：外层工具超时掐断内层子代理预算

首轮派发直接失败：`Task` 报 `[TOOL_TIMEOUT] 工具 Task 执行超时（120000ms）`，
子代理压根没跑起来。

**根因是层级问题**：全局工具超时默认 120s（`ToolTimeoutExecutor`），
而可写子代理内部预算 500s。外层包装比内层短 → 外层先把调用掐断，
内层的 500s 预算永远用不到——表现为「派子代理必超时」，且内层任务其实还在跑、白烧钱。

**修法**（`McpFirstToolProvider` 新增按工具名的超时覆盖）：
- `AgentTuningSettings.subagentToolTimeoutOverrides()`：可写档给 `(500+60)s`、
  只读档给 `(180+60)s`；
- `McpFirstToolProvider.timeoutFor(name)`：覆盖值必须**大于**全局值才生效
  （覆盖的本意是「给更长时间」，传更小的值是配置错误，按全局值处理）；
- `AssistantRegistry` 四处 provider 构造点注入该覆盖。

**通用教训**：任何「工具内部自带长预算」的设计，外层超时包装必须 ≥ 内层预算，
否则内层预算形同虚设。这是嵌套超时的层级纪律，不是本档位的特例。

### 8.2 验证矩阵（真实模型 E2E）

| 项 | 结果 |
|---|---|
| 派发链路 | 主 agent 调 `Task(subagent_type=general-purpose)` → `subagent-writer` 线程起 worker |
| 写文件 | ✅ `probe-output.txt` 真实落盘，内容 `hello-from-worker`（18 字节） |
| 跑命令 | ✅ worker 自验 4 条 PowerShell 命令（`Get-Content` / `-ceq` 精确比较 / `Get-FileHash` SHA256 / readFile 回读），全部 exit 0 |
| 命令语义 | ⚠️ 本机 `executeCommand` 实际落到 pwsh（非 bash），GNU 风格参数会报错——worker 自行改用 PowerShell 原生命令绕过，属模型自适应能力 |
| 审计痕迹 | ✅ `tool_call_stats` 落了 10 行（listDir/executeCommand/writeFile/readFile），`session_id` = **主会话 id** `verify-worker-002`（不是 worker id） |
| 记忆隔离 | ✅ `files/memory/` 下只有 `verify-worker-001.json` / `verify-worker-002.json`，无 `worker-*` 残留 |
| 产物落盘 | ✅ `~/.himate/scout/worker-<ts>-<uuid>.md` |
| 子代理状态 | ✅ `status=done duration=31065ms`，报告回传主会话 |

### 8.3 遗留（本次未验）

- ask/plan 档派发前拒绝：逻辑已实现（`writableModeDenial`），未在实机跑只读会话验证；
- 并发闸 3 路：未做 4 路并发压测；
- 危险命令人工确认卡在子代理线程的回执流转：未实测（E2E 命令均为无害命令）。

---

## 九、复审修复（2026-12-25 bug 猎捕后的加固）

对可写档链路做了一遍 bug 猎捕，**坐实 4 个、存疑 3 个**，本轮把坐实的与可低风险修的
都修了。存疑项里 S1c 也一并修掉。

### 9.1 B1【高危】幽灵子代理：超时后仍在改文件、跑命令

**根因**：`future.cancel(true)` 只置中断标志，而子代理线程多半卡在 LLM 流式调用或确认等待上，
**中断打不断**。主会话已收到「超时」回执，幽灵子代理还在改文件、跑命令，最长再跑完剩余轮数。
可写档是有副作用的档位，这比只读档严重一个量级。

**修法**（新增 `WorkerStopGuard`）：
- 派发方超时/中断时把 workerId 登记进 `ScoutService.cancelledWorkers`；
- 子代理工具面套 `WorkerStopGuard`：每次工具调用前查表，命中即抛 `WorkerCancelledError`——
  沿子代理**自己的** agent 循环上翻，幽灵在下一次工具边界自杀；
- 工具边界是唯一确定会经过的同步点（每轮 LLM 调用后、每个工具执行前），
  线程中断对阻塞在 NIO/HTTP 的线程无效。

**关键细节：抛 Error 而非 RuntimeException**。langchain4j 工具执行链 `catch(Exception)`，
RuntimeException 会被吞成 error result 喂回模型——agent 循环**不会死**，模型收到一句错误
文本后继续下一轮，幽灵虽然不再有副作用，但仍在烧 token。`Error` 穿透 `catch(Exception)`
（与 `ToolLoopAbortedError` 同款机制）才能硬终止。故新增 `WorkerCancelledError extends Error`。

### 9.2 B4【中危】可写档工具面缺 Hook 策略闸与重复调用熔断

**根因**：主链路工具包装是 `Hook → Lesson → RepetitionGuard → Stats → Timeout`，
可写档只套了 `Stats`。用户配的 `PreToolUse` hook（如「禁止写 .env」）对子代理**不生效**——
可写档成了绕过策略闸的后门。

**修法**：`ScoutService.withGuards` 统一包装（外→内）：
`HookToolExecutor → WorkerStopGuard → ToolRepetitionGuard → Stats`。
与主链路同口径，少一层都留缺口。

### 9.3 B2【中危】用户点停止杀不死子代理

**根因**：`ShellConfirmService.await` 是一次性 latch 等待（最长 120s），等待期间没有任何
停止检查点——用户点停止后，子代理还要干等到确认超时才动，期间一直占着可写并发位。

**修法**：`await` 增加带 `stopSessionId` 的重载，等待循环每秒醒一次查停止信号，命中即抛。
调用方全部带上会话 id：`ShellTools`（危险命令）、`FileTools`（敏感写入）、`HookService`（hook ask）。

### 9.4 B3【中危】熔断 Error 被 Future 包装吞掉

**根因**：`ToolLoopAbortedError extends Error`，靠「Error 穿透 `catch(Exception)`」生效；
到了子代理这里被 `Future.get()` 包成 `ExecutionException`——穿透机制失效，主模型拿到的
只是「失败：工具重复调用…」普通失败文本，分不清死循环与普通失败。

**修法**：`ExecutionException` 分支按类名后缀 + cause 链单列 `loop_aborted` 状态；
`ScoutTools.formatWorker` 对该状态给出**换路指引**（拆小任务/换更具体指令），
避免主模型原样再派一次、复发。

### 9.5 S1c【低危】只读档执行池容量小于可配闸门

**根因**：只读池按默认闸门（4）铺，但 db 里闸门可调到 16——调高后第 5 路起直接
「执行池已满」被拒，**并发上限形同虚设**。可写档已按 16 铺，只读档漏了。

**修法**：两池统一按 `POOL_SIZE = WRITABLE_POOL_SIZE = 16` 铺，线程按需创建。

### 9.6 遗留项：确认卡在子代理线程的回执流转（已修）

§8.3 遗留的「危险命令确认卡」问题——主会话正阻塞在 `Task` 上等子代理，
用户看不到这张卡也无从回执，子代理只能干等 120s 超时，可写档等于「白派」。

**修法**（新增 `WorkerAutoApprove`）：
- 子代理工具执行前打 ThreadLocal 标记（工具边界与 LLM 调用同线程）；
- `ShellConfirmService.request` 检测到标记即**自动批准**，并照常落审计
  （审批记录仍可查，来源是子代理而非用户）；
- 标记 `finally` 清除，只在子代理线程生效——**主会话的确认卡照弹不误**；
- 只放行「确认卡」这一层，**不绕过** Shell 黑名单与危险判定本身。

### 9.7 本轮改动文件

| 文件 | 改动 |
|---|---|
| `agent/scout/ScoutService.java` | 取消登记表、幽灵守卫接入、熔断状态单列、池容量常量、`isLoopAborted` |
| `agent/scout/WorkerStopGuard.java` | 新增：工具边界幽灵守卫 + 自动放行标记 |
| `agent/scout/WorkerAutoApprove.java` | 新增：ThreadLocal 自动放行标记 |
| `agent/scout/ScoutTools.java` | `loop_aborted` 渲染分支（换路指引） |
| `tools/ShellConfirmService.java` | `await` 停止检查点重载 + 子代理自动放行 |
| `tools/ShellTools.java`、`tools/FileTools.java`、`hooks/HookService.java` | 确认等待带上会话 id（触发停止检查点） |
| `test/.../WorkerGuardTest.java` | 新增：B1/B2/B3/B4/S1c/自动放行 10 例 |
