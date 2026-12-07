# HiMate 下午代码评审报告（13:40–17:18）

**范围**：`8178241..HEAD`，12 提交，37 文件，+1207/-267（全量 diff 2264 行，人工逐块评审）
**证据**：编译产物已在 `backend/target/classes`（OfficialSdkMcpClient/McpToolGuard/StopSignalRegistryTest 等 class 存在）；`io.modelcontextprotocol.sdk:mcp-core:2.2.0` 已在本地仓库解析。单测结果归主流程验证门禁，本报告不重复跑；既有存量失败（ShellToolsTest×2、MemoryControllerTest×1）不计入。

**结论先行**：2 个 P0、4 个 P1、6 个 P2。两个 P0 恰好落在今天两大主题（真停止、MCP 自愈）的核心路径上——不是架构错，是接线漏，修法都很小。**修完 P0 前不建议合入。**

---

## 主题一：MCP 重构（官方 SDK 接入 / 自愈 / 守卫 / CRUD / 编辑 UI）

### 亮点
- **rebuildIfDue 的防御三件套齐**：`replaced` 校验防跨 reload 顶替（快照已换则弃用新客户端）、先替换快照后关旧客户端（工具面无空窗）、60s 去抖防重建风暴（McpManager.java:127-176）。
- **自愈动机链路记录完整**：beta28 SSE 回传通道坏死 → 内置重连走同一坏通道无法自愈 → 只有重建能救，注释与 ARCHITECTURE.md 相互印证，后人可考古。
- **McpToolGuard 超时标记串设计巧妙**：langchain4j 超时走 `isError=false` 普通文本是框架盲区，用私有 ASCII 标记（TIMEOUT_MARKER）识别改写，配 115 行专项单测覆盖 execute/executeWithContext 两条路径。

### 发现

**P1-1｜自愈重建失败泄漏客户端**（d22d9ff，OfficialSdkMcpClient.java:62 + McpManager.java:244/127）
- 问题：构造器里 `this.delegate.initialize()` 抛出时 McpSyncClient/HttpClient 不关闭；`load()` 与 `rebuildIfDue` 的 catch 只记日志不释放。
- 危险：服务挂掉正是常态场景——对一个死 http server，自愈巡检每 60s 重建失败一次，每次泄漏一个 HttpClient（连接池 + selector 线程），长驻进程无限累积。
- 修法：构造器内 try/catch，`initialize()` 失败时先 `delegate.closeGracefully()` 再抛。

**P1-2｜McpToolGuard 对官方 SDK 路径失效**（86b5706+6d215cd，OfficialSdkMcpClient.java:143 ↔ McpToolGuard.java:66-77）
- 问题：`OfficialSdkMcpClient.executeTool` 吞掉一切异常返回 `isError=true` 的裸文本（`"工具调用失败：" + e.getMessage()`，可为 null）；而 McpToolGuard 只改写两种形态——抛出的异常、`isError=false` 含超时标记。`isError=true` 的结果原样透传。
- 危险：官方 SDK 是 http 类 server 的新默认通道，其所有失败都绕过重试指引改写，模型看到裸错误「见错就弃」——与 6d215cd 的目标直接冲突；两条传输路径错误口径不一致（builtin sse/stdio 有指引，官方 http 没有）。
- 修法：SDK 客户端失败改抛异常交 guard 统一改写；或在失败分支直接复用 guard 的指引文案（抽公共方法）。

**P2-1｜reload 不清自愈状态**（d22d9ff，McpManager.java:64-66/185-196）
- `reload()` 不清 `healFailures`/`lastRebuildAt`：pre-reload 残留失败计数可在 reload 后对同名健康客户端触发一次多余重建；已删除 server 的条目永久滞留。修法：reload 时两 map 按需清理。

**P2-2｜joinContent 健壮性**（86b5706，OfficialSdkMcpClient.java:160-172）
- `result.content()` 未判 null（畸形 server 缺 content 字段有 NPE 风险）；`structuredContent` 完全忽略——仅 structured 输出的工具恒显「(工具无返回内容)」。

**P2-3｜headers 无装载期校验**（86b5706，OfficialSdkMcpClient.java:55-58）
- 自定义头经 `addHttpRequestCustomizer` 每请求注入，非法值（如含换行）在每次调用时抛 IllegalArgumentException 且面目全非；构造时一次性校验 fail-fast 到 ServerStatus.error 更好。

**P2-4｜raw 接口回显敏感值**（4adde9a，McpController.java `/mcp/servers/{name}/raw`）
- 返回完整原始 config 含 headers Authorization / env 密钥，前端编辑预填会回显到文本域。鉴权面与既有 CRUD 一致（AuthFilter `/api/**` 强制 JWT + LocalOnlyFilter 回环限制），**非新洞**，仅提示知悉。

---

## 主题二：真停止语义（StopSignalRegistry / StopCheck / 工具检查点 / HiMateService）

### 亮点
- **架构选择正确**：langchain4j 1.18 物理上无法中断流式调用（ResponseHandle.cancel 被丢弃），杀点选在工具边界（工具执行占着 agent 循环线程，抛异常即杀死循环）是约束下的正解；注释把这条硬约束讲清楚了。
- **grep 循环检查点逃逸路径正确**：FileTools.searchFile 内层 `catch (IOException | RuntimeException ignored)` 不覆盖循环顶部的 StopCheck（FileTools.java:409 在读文件 try 块之外），外层只拦 SearchTimeout/IOException（:447-452），UserStoppedException 正确穿透到 agent 循环。
- **StopSignalRegistry 本身设计+测试完备**：clearIfFresh 的时刻语义（开工晚于置位即残留清除）、幂等、非法输入空转，67 行单测全覆盖——**只差接线，见 P0-2**。
- 放锁三重防线（自杀/自然收尾/看门狗兑底）保留完整，媒体回合无 hub 的立即放锁分支未退化。

### 发现

**P0-2｜停止信号残留，误杀下一回合首个工具**（27dac66，HiMateService.java + StopSignalRegistry.java:65）
- 问题：`clearIfFresh` 全仓库**无生产调用点**（grep 证实仅测试引用）；自然收尾、收尾器、废弃看门狗均不清 `stopSignals`（全仓仅 3 个调用点：cancelStream 置位 ：1025、onError 自杀清 ：1295、deleteSession 清 ：1859）。
- 复现：用户在**纯文本回复**（停止后无工具边界可命中）时点停止 → 回合自然收尾 → 信号滞留 → 下一条消息（哪怕隔几轮）**第一个工具调用**被 UserStoppedException 误杀，回合误标 INTERRUPTED + 弹「已停止本轮回复（已完成的部分已保留）」错误卡；若后续回合都是纯文本，信号无限期滞留。
- 危险：这是「停止纯文本回复」这一最常见场景的必然残余，直接违背「标记只属于当前正在跑的回合」的类注释承诺；用户感知为「没头没脑被停止」。
- 修法（二选一，推荐①）：① chatStream 拿锁处（HiMateService.java:581 附近，与 `stoppedTurns.remove` 同点）记录 startedAt 并调 `stopSignals.clearIfFresh(sessionId, startedAt)`；② 收尾器自然收尾分支补 `stopSignals.clear(sessionId)`。

**P1-3｜长 shell 命令运行中停止无效**（27dac66，ShellTools.java:226-234）
- 问题：进程等待只有 `proc.waitFor(timeout)` 一挡，StopCheck 在**进程结束后**才拦（:234）。
- 危险：shell 跑 300s 时用户点停止，流式输出停了但**锁仍被占用至命令自然结束**（此后才抛出自杀），与「真停止/锁即刻释放」承诺相悖；期间前端静默重试（见 P0-1）会持续撞锁。且命令已执行、结果被丢弃（执行不可撤销但不读结果），审计上易误读。
- 修法：waitFor 改轮询（500ms 步进 + StopCheck.throwIfStopped），命中即 killTree 后抛出。

**P1-4｜USER_STOPPED 专路 SSE 事件永远不可达**（27dac66，HiMateService.java:1296-1300 + StreamHub.java:226-238）
- 问题：cancelStream 已 `hub.completeAll()`（closed=true、subscribers 清空），onError 自杀路径的 `hub.send(USER_STOPPED)` / `hub.send(done)` 是对空订阅者集的空转——事件永远发不出去。
- 危险：ARCHITECTURE.md「前端静默重试路径感知」不成立；观看端窗口收不到停止终态（只在 cancelStream 时刻被 complete 掐断，气泡停在无标记状态）。发起端窗口靠本地 abort 标 stopped，恰好掩盖了死发送。
- 修法：删除死发送（终态已由 turnStore.finishTurn(INTERRUPTED) 直写），或经 `/chat/streams/active` 暴露终态供观看端感知；至少修正注释与文档。

**P2-5｜isUserStopped 的按名匹配扩大误判面**（27dac66，HiMateService.java:1394-1406）
- `t.getClass().getName().endsWith("UserStoppedException")` 分支：本类编译期可见，instanceof 走 cause 链已足够；按名匹配反而让任何同名类（伪造/未来挪包）误判为用户停止。低风险，建议删字符串分支。

**P2-6｜StopCheck 静态 bind 依赖面窄**（27dac66，StopCheck.java:34-38）
- registry 由 FileTools/ShellTools 构造器 bind，WebFetch/GuardedSearch/HistoryRecall 只调用不注册；任一绑定类缺席（切片测试、未来重构删类）时 registry==null → **所有**停止检查静默放行且无日志。建议独立 @Configuration 集中 bind，或 registry==null 首次命中时 warn 一次。

---

## 主题三：前端 useSSE 大改 / chatStore / 停止态 UI

### 亮点
- **排队机器拆除方向正确**（-198 行）：90s 轮询 + 令牌 + 消息合并三套机器换成一个 1.5s setTimeout，复杂度断崖式下降——但见 P0-1，拆除时丢了两道关键守卫。
- **AbortError 无条件保留气泡**修复了真实竞态（abort 时刻最后的 toolCall SSE 帧可能未消费，旧 hasOutput 判断会误撤气泡），注释如实记录了旧缺陷成因（评审 A3 62de866 兜底不可达）。
- chatStore.updateMessage 克隆补 `stopped` 字段（chatStore.ts:680），停止态随消息持久化不丢；TurnProcess 停止态优先于错误的展示语义正确（用户主动停 ≠ 失败）。

### 发现

**P0-1｜silentRetryAfterStop 三重缺陷合成事故**（fa8b8f9/e0a988d/27dac66，useSSE.ts:500-535 + 587-602 + 551）
- ①**计数上限永不生效**：`retryKey = ${sid}:${assistantId}`，而每次重发经 streamChat 生成**新 assistantId**（:551）→ 计数永远是 1，「上限 5 次防打转」不可达 → 服务端锁不释放时以 1.5s 间隔**无限重试风暴**（旧实现有 90s + 3 次双上限）；「耗尽补错误气泡」分支（:504-513）是死代码——e0a988d 要修的「计数落空转」以另一种形式回来了。
- ②**丢了 abortRefs 守卫（最危险）**：旧 queueRetryAfterStop 明确检查「同会话又起了新流 → 顺延等待」；新实现 setTimeout 里只查 dismissedStreams（:520-524）。1.5s 窗口内用户发新消息 → 定时器触发 streamChat → 开头 `abortRefs.get(sid)` 命中 → **把用户刚发的新消息连同服务端回合一起杀掉**（cancelStream 置停止信号 → 新回合工具边界自杀 → INTERRUPTED），旧消息顶替新消息。配合①的无限重试，busy 期间用户发的任何新消息都会被反复杀死。
- ③**busy 路径占位气泡不撤除**：SESSION_BUSY（非观看，:371-373 → :590）先经 error 事件把「该会话正在处理上一个请求…」写进占位气泡，onBusyStopped 后占位气泡无人 dropMessage（观看分支 ：598 有 drop，busy 分支没有）→ 每次碰撞残留一条错误气泡，无限重试时**气泡堆积**。
- 修法：retryKey 改按 sid 计数（受理成功时重置，:602 现有清理点即为此设计）；setTimeout 内先查 `abortRefs.current.has(sid)` 再发；onBusyStopped 分支补 `dropMessage(assistantId, sid)`。

**P2-7｜watchRetries 键泄漏**（同上，useSSE.ts:54/602）
- 每条消息一个键、成功只删当前键，历史键永久滞留（量小，随 P0-1 修法一并消除）。

---

## 主题四：前端小改（券面板 / 场景弹窗 / 输入框下拉 / ShellTab 布局）

### 亮点
- 券面板「去聊天领券」反色圆角方块（`color: var(--color-bg); background: var(--color-text)`）系统性解决暖色主题对比度问题，且补了 `status?.enabled` 门控（d3cd9cd）。
- ShellTab `settings-skill__main` 恢复注释标注了误删来源 commit（86cff6b），CSS 修复可追溯（b21762f，已评审，本评快过）。
- 输入框下拉胶囊化 + 自绘箭头 + option 跟随主题，prefers-reduced-motion 类细节未破坏（27ebcf1）。
- 均为低风险样式/布局修复，无阻塞发现。

---

## 汇总

| 级别 | 编号 | 位置 | 一句话 |
|---|---|---|---|
| P0 | 1 | useSSE.ts:500-602 | 静默重发机器：上限失效+杀新消息+气泡堆积，三缺陷合一 |
| P0 | 2 | HiMateService/StopSignalRegistry | 停止信号残留误杀下一回合首个工具（clearIfFresh 未接线） |
| P1 | 1 | OfficialSdkMcpClient:62 | initialize 失败泄漏客户端，自愈每 60s 泄一个 |
| P1 | 2 | OfficialSdkMcpClient×McpToolGuard | 官方 SDK 路径错误绕过重试指引改写，守卫失效 |
| P1 | 3 | ShellTools:226-234 | 长命令运行中停止无效，锁占用至命令结束 |
| P1 | 4 | HiMateService:1296 | USER_STOPPED 事件发向已清空的 hub，永远不可达 |
| P2 | 1-7 | McpManager/OfficialSdkMcpClient/StopCheck/isUserStopped/watchRetries | 自愈状态清理、NPE 防御、header 校验、bind 集中化、按名匹配、键泄漏 |

**总评：🟡** —— MCP 传输层重构与真停止语义的架构方向都对、注释质量罕见地高（事故考古链完整）；但两个 P0 都在自己主题的核心路径上：P0-1 让「停止后立即重发」这一设计目标在最常见时序下反噬用户的新消息，P0-2 让「真停止」在纯文本场景留下「没头没脑杀下一回合」的地雷。两者修法都小（各约 10 行内），修完可转 🟢。

---

## 核实记录（二轮对照代码证据，2026-12-07）

全部 P0/P1 逐条核实成立；P2 抽查 2 条（P2-2/P2-5）属实。

- **P0-1 成立**：`retryKey=${sid}:${assistantId}`，重发经 streamChat 每次生成新 assistantId（useSSE.ts:551），计数恒 1，`>=5` 上限不可达（:502-516）；setTimeout 内只查 dismissedStreams 不查 abortRefs（:519-535），1.5s 窗口内新消息会被 streamChat 开头的 `existing.abort()`（:545-548）连同服务端回合一起杀掉；SESSION_BUSY 路径占位气泡被 error 事件污染后无人 dropMessage（:339-345 与 :372），观看路径有 drop（:599）busy 路径没有 → 气泡堆积。
- **P0-2 成立**：`clearIfFresh` 生产代码零调用（仅 StopSignalRegistryTest 引用）；stopSignals 仅 3 个调用点（cancelStream 置位 :1025、onError 自杀清 :1295、deleteSession 清 :1859）；拿锁处只清 stoppedTurns 不清 stopSignals（:581）——纯文本回合自然收尾后信号残留，下一回合首个工具被误杀。
- **P1-1 成立**：构造器 `this.delegate.initialize()`（OfficialSdkMcpClient.java:62）抛出时 delegate/transport 不关闭；rebuildIfDue catch 只记日志（McpManager.java:178-180），死 server 每 60s 泄漏一个客户端。
- **P1-2 成立**：executeTool catch 全部异常返回 isError=true 裸文本（OfficialSdkMcpClient.java:141-145），不抛出；McpToolGuard.execute 只改写「抛出异常」与「isError=false 含超时标记」（McpToolGuard.java:46-52、61-66）——官方 SDK 路径全部失败绕过指引改写。
- **P1-3 成立**：`process.waitFor(limit, SECONDS)` 单挡阻塞（ShellTools.java:229），StopCheck 在进程结束后才拦（:234）——长命令运行中停止不生效，锁占用至命令自然结束。
- **P1-4 成立**：cancelStream 先 `hub.completeAll()`（HiMateService.java:1054，subscribers.clear），onError 自杀路径 `hub.send(USER_STOPPED)`（:1296-1297）遍历空订阅者集，事件永不可达。

## 门禁证据

- 后端 `mvn test`：718 测试，3 失败均为既有存量（ShellToolsTest×2、MemoryControllerTest×1，12-06 晚间引入），与本次范围无关；本次新增 StopSignalRegistryTest 4/4、McpToolGuardTest 5/5、McpFirstToolProviderTest 4/4 全绿
- 前端 `npm run build` 绿
- Checkstyle 随构建通过

---

## 修复记录（2026-12-07，6 处全修）

| 编号 | 文件 | 修法 |
|---|---|---|
| P0-1 | useSSE.ts | 重试计数改按会话键控（新 assistantId 不再使计数落空）；setTimeout 内先查 abortRefs——窗口期新消息安静放弃不顶替；busy 路径重发前 drop 被污染的占位气泡；watchRetries 注释同步 |
| P0-2 | HiMateService.java:582 | 拿锁处（stoppedTurns.remove 同点）调 `stopSignals.clearIfFresh(sessionId, now)` 清上一回合残留信号；开工后新置位不受影响 |
| P1-1 | OfficialSdkMcpClient 构造器 | initialize() 失败先 closeGracefully 再抛，自愈巡检不再泄漏客户端 |
| P1-2 | McpToolGuard + OfficialSdkMcpClient | 指引文案抽为包内静态 `failureGuidance`；SDK 路径失败分支复用，两条传输通道错误口径一致 |
| P1-3 | ShellTools.run | 新增 `waitForStoppable` 500ms 轮询等待（步进内 StopCheck）；命中停止 killTree 后自杀；连带修广捕 catch 吞 UserStoppedException（特定 catch 前置放行——原实现自杀降级为错误文本，从未真正逃出 run()） |
| P1-4 | HiMateService onError | 删除发向已 completeAll hub 的 USER_STOPPED/done 死发送，终态经 turnStore 直写；通用错误分支反转避免空 if |

## 门禁证据

- 后端 `mvn test` 全量：718 测试，3 失败均为既有存量（MemoryControllerTest×1、ShellToolsTest×2，12-06 晚间引入），与本次修复无关；修复过程中引入的 1 处编译错误（广捕 catch 重抛受检异常）已改为特定 catch 前置，复跑确认清零
- 前端 `npm run build` 绿（26.8s）
- Checkstyle 随构建通过
