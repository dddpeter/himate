# PLAN-AUTO-PLAN-EXECUTE：吸收 deepseek-harness 四项机制，让复杂任务自动「先规划、再执行、做完才停」

> 2026-12-26 定稿并实施（阶段 1–4 已入库，出入见下方「实施记录」）。来源：对 D:\code\deepseek-harness（dsh，DeepSeek 开源 TS agent harness，8160 个 TS 文件）的调研——长任务容错核到代码行级，plan / todo / 子代理读了子系统文档、包 README 与默认配置（`packages/bundle/base/cordis.patch.yml`）。
> 目标：himate 的零件（plan 档、子代理、todo、自动续跑、重试、熔断）都已具备，缺的是把它们自动串起来的编排层——「判定该不该先规划 → 交计划 → 清单落库 → 按计划执行 → 做完才停」。本 plan 补这一层，每项独立可回滚，不动 langchain4j 工具循环。
> 体例沿用 PLAN-AGENTSCOPE-BORROW；调研结论存在记忆 `deepseek-harness-reference`。

## 实施记录（2026-12-26，阶段 1–4 已入库；T7 / T8 未做）

下文各节是动手前的设计；实际落地有以下出入，**以本节为准**。

| 项 | 设计原文 | 实际落地 | 原因 |
|---|---|---|---|
| T2 校验门槛 | 正文 ≥200 字 | ≥60 字即可提交；≥200 字才存档到 `docs/plans` | 误判进规划的琐碎任务要能交一份简短计划脱身，不该为凑字数注水 |
| T3 落库入口 | 经 `TodoTools.seedFromPlan`（复用 parse 校验） | `PlanSubmitTools.seedChecklist` 直接构造条目调 `TodoStore.replace` | 清单出自服务端解析而非模型 JSON，无需再过模型的宽容解析层 |
| T4 受阻出口 | 「改写该项说明原因」 | 条目内容以 `[受阻]` 开头（或删除）即视为已处置，不计入未完成 | 只改写说明而状态仍是待办时，闸门会一直判未完成、空转到达上限；需要一个机械可判的出口 |
| T4 前端上限 | `TODOS_PENDING` 上限同 5 段 | 沿用 20 段硬上限；5 段上限由后端把关 | 前端本地段号是各错误码共用的计数，压到 5 会误拦后端的合法续跑 |
| T4 停手后 | 未约定 | 停手时保留执行阶段并记 `resume_blocker`；清单全部完成才回到 auto | 用户发「继续」时仍按执行计划走 |
| T5 委派指引 | 「同一条回复里一起启动」 | 只说同批派发、不承诺并行 | LangChain4j 1.18 流式链路未配工具执行器时工具调用顺序执行，HiMate 未配；真正的并行属 T7 |
| T6 `Retry-After` | 截获非 2xx 响应头并取用 | **未做** | 见下方核验项 1 |
| T6 事件 | `sendProcess("llm-retry", …)` | `notice` 事件 `type=llm_retry`，前端复用压缩横幅与顶栏状态字 | 不新造组件与样式，全部主题通用 |
| 设置项 | 仅列了 3 个开关 | 7 项全部接入设置 → 运行环境 → Agent 参数 | 只能手改数据库的开关对用户不可达 |

新增设置项（db 键，括号内为默认值）：`agent.plan.auto-plan-first`（开）、`agent.plan.require-approval`（关）、`agent.plan.completion-gate`（开）、`agent.plan.gate-max-continuations`（5）、`agent.todo.max-in-progress`（4）、`agent.llm.transient-retries`（4）、`agent.llm.backoff-max-ms`（30000）。

未做的验证：界面未实机走查（设置页新分组、重试提示横幅）；规则判定阈值未用真实历史消息回放校准（核验项 4）；「闸门续跑 → 清单清空」的端到端链路未在运行实例上跑过。

实施中顺带修掉的两处陈旧测试（生产代码早已变更、用例一直必红，与本 plan 无关）：`PlanArchiveServiceTest` 桩的是 `modeOf` 而生产读 `turnModeOf`；`LlmStreamCancellationTest` 断言未归属链路原样透传，而 `aa94fb1` 起已包一层归因监听。

## 实施前评审（2026-12-26，对 himate 真实代码核验）

- ✅ **T1+T2+T3 成立，阶段 1 照做**：himate 的 plan 档是会话粘滞值、只能人切（`ChatModeService`），转执行靠点「执行计划」按钮（`PlanExecPanel` 发一条「请按照上一份计划开始执行」）；craft 档系统注入为零，清单只能靠模型自己调 `todoWrite`。自动链路缺的正是「阶段状态 + 计划出口 + 清单落库」三件。
- ✅ **T4 成立，但只对有清单的任务生效**：续跑现在全是被动触发（预算耗尽 / 流故障 / 输出截断 / 插话未消化 / 上下文超限），模型主动收工而清单没做完没人管。与 2026-12-12「停止=完成」（`auto-resume` 默认关，见 `application.yml`）的关系：闸门只在任务走过计划、有清单时生效，且有机械完成判据与两条上限，不是无判据的裸续跑——默认开，给开关。
- ⚠️ **T5 拆两半**：委派指引是纯文案，照做；「并行进行中」要动 `TodoTools.parse` 的硬校验（多于一条 in_progress 直接报错），默认上限取 4 并可配。
- ⚠️ **T6 收窄**：只做指数退避封顶 + `Retry-After` + 重试事件可见，不做 `always` 无上限模式。`Retry-After` 依赖响应头截获对非 2xx 响应也生效，列为核验项；不成立则本期只做退避。
- ⚠️ **T7 降 P2**：非阻塞子代理要动 `ScoutService` 的同步阻塞 join、加完成通知通道、处理后台回合里确认卡的归属，改动大，单出 plan。
- ⚠️ **T8 降 P2**：todo 过时提醒便宜但收益小，阶段 1 落地后看实际是否需要。
- ❌ **砍掉「LLM 判复杂度」**：himate 在 LLM 分类上栽过两次（意图路由截胡；分类器撞配额致主模型正常也起不了回合）。复杂度判定用零 LLM 的规则 + 模型自判，不新增分类调用。dsh 自己也没有自动判定——计划模式靠 `/plan` 手动开。
- 已有对位、不重做：流空闲看门狗（PLAN-LLM-STREAM-IDLE-WATCHDOG）、畸形工具参数恢复（PLAN-MALFORMED-TOOL-ARGS-RECOVERY）、重复调用熔断（`ToolRepetitionGuard`）、上下文超限压缩重试（`sendContextOverflow`）、断点续跑（PLAN-TURN-RESUME）。
- 执行序：阶段 1（T1+T2+T3）→ 阶段 2（T4）→ 阶段 3（T5）→ 阶段 4（T6）；T7 / T8 缓做。

## 调查结论（速览）

dsh 的长任务设计 = 分层设防、每层有上限（请求重试 5 次封顶、压缩连续失败 3 次暂停、重试耗尽即停等人）+ 一个持久的 goal（空闲且未完成就再开一轮，同一条件连续受阻 3 轮才认）。himate 的容错层已大体对齐甚至更严，差的是「任务没做完就别停」这一层，以及 plan / 子代理 / todo 三者之间的自动衔接。

## 值得借鉴的六项（按优先级）

### T1. 回合级工作阶段（源：dsh `plan/mode` 会话事件，每个模型请求在 pre-step 应用当前状态）

**dsh 做法**：计划状态是记日志的会话事件，持久可回放；激活期间每次模型请求都带一段指引；软性指引，工具目录不变（为保 KV 缓存），靠调用时读状态约束。

**himate 现状**：对话模式是会话粘滞值（app_config `chat.mode.<sessionId>`），只能人切；craft 档系统注入为零；没有任何「这个任务该不该先规划」的判定。

**落法**：
1. 新增 `chat/WorkStageService`（照 `ChatModeService` 的形态：ConcurrentHashMap 缓存 + app_config 持久化，键 `chat.stage.<sessionId>`，值 `{stage, planPath, gateCount, lastGateDigest}`）。阶段：`auto`（默认）/ `plan`（规划中，写类工具关闭）/ `execute`（执行中）/ `done`。
2. 进入 `plan` 的两条路：(a) 规则判定 `PlanFirstHeuristic.shouldPlanFirst(message)`，纯 Java、零 LLM 调用；(b) 模型自判——`auto` 阶段的提示词引导「任务大就先调 `submitPlan`」，不拦写工具。
3. 规则初版（单测钉样例，阈值可调），命中任一即进 plan：消息含「计划 / 方案 / 先规划」；编号列表 ≥3 项，或「先…再…然后…最后」≥3 个；提到 ≥3 个文件路径；命中「重构 / 迁移 / 评审 / 审查 / 排查 / 批量 / 全部 / 逐个」且字数 ≥60；消息字数 ≥300。误判代价可控：进 plan 后模型交一份 1–2 条的小计划即可继续，多花一个工具轮。
4. 重置：`streamToken` 开工处（`lockTurnMode` 旁）按 `AgentTurnStore.isResumeLike` 判定——非续跑的新消息重置为 `auto` 并跑规则；续跑段继承。阶段存 app_config，重启后仍在。
5. 每轮注入（`AssistantRegistry.baseTransformers`，模式锚点旁）：`plan` 阶段注入规划指引；`execute` 阶段注入「【执行计划】+ 按清单执行」；`auto` 阶段在 craft 档下注入一句轻引导——「开始前先掂量任务体量：会改动多处、步骤在 3 步以上或需求有歧义时，先只读调研并调用 submitPlan 提交计划再动手；琐碎任务直接做。」
6. 写门：`readOnly` 不动，新增 `writeDenial(sessionId, toolBrief)`——plan 阶段返回「当前处于规划阶段，先调用 submitPlan 提交计划，批准后才能 <操作>」，否则回落只读档文案或放行。三处门（`FileTools.chatModeDenial`、`ShellTools.chatModeDenial`、`ScoutService.writableModeDenial`）改调它，调用点不动。
7. 边界：只在 craft 档生效，用户选了 ask / plan 档时阶段恒为 `auto` 且不注入（避免与档位提示词打架）；同步 `chat` 链路不跑规则。
8. 开关：`agent.plan.auto-plan-first`（默认 true）。

**plan 阶段指引（草案）**：

```
【规划阶段】本任务先规划后执行。写类工具（写文件、执行命令、可写子代理）在计划批准前不可用。
先用只读工具把必要事实查清——代码在哪、现有行为如何，自己查，不要问用户；只有该用户拍板的选择才问。
查清后调用 submitPlan 提交计划：以 # 标题开头的 Markdown，写明目标与验收标准、按子系统分组的改动、
接口与数据流变化、边界与失败处理、测试，末尾一份 `- [ ]` 执行清单。计划要做到别人照着做不需要再做设计决定。
```

### T2. 计划出口工具 `submitPlan`（源：dsh `exit_plan_mode`）

**dsh 做法**：要求以 `#` 开头的完整 markdown 计划，经用户交互 seam 呈交评审；批准后退出计划模式进入执行；「继续规划」带着反馈打回重交。

**himate 现状**：plan 档让模型输出带「—— 计划结束 ——」的文本，服务端存档（`PlanArchiveService`）；转执行靠人点按钮。自动链路缺这一跳。

**落法**：
1. 新增工具 `submitPlan`（`chat` 包新类 `PlanSubmitTools`，注册进 CHAT 家族，与 scoutTools 同款字段注入）。入参 `plan`（markdown）。
2. 校验：有 `#` 标题、正文 ≥200 字（沿用 `PlanArchiveService.MIN_PLAN_CHARS`）、含执行清单（≥1 条 `- [ ]`）。不满足就返回具体缺什么让模型重交，不炸回合。
3. 存档：把 `PlanArchiveService` 的写文件部分抽成 `archive(sessionId, body)` 供两处复用，plan 档收口路径不变；路径写入阶段状态 `planPath`。
4. 审批：默认自动放行（`agent.plan.require-approval=false`）。开启后走通用确认信封协议（与 ConfirmPanel 同链路，不新造审批）；被拒时带回用户反馈，模型修订后重交。
5. 放行后阶段置 `execute`，工具返回：「计划已批准并进入执行阶段，清单已建立（N 项）。现在按清单执行：每项开工标 in_progress、完成含验证后标 completed；剩余项需要用户决定或受阻时，在清单里改写该项说明原因后再收尾。」同一回合的工具循环直接继续，不开新回合。
6. 手动链路顺带接上：plan 档提示词同步要求计划末尾带 `- [ ]` 执行清单（改一行）；之后用户点「执行计划」发来的那条消息，若最近的存档计划含勾选项，同样走 T3 落清单并置 `execute`，没有勾选项则只置 `execute`。

### T3. 计划勾选项自动落 todo（源：dsh 计划指引「规划阶段不用 todo_write，它只跟踪批准后的实施」）

**himate 现状**：清单只能靠模型自己调 `todoWrite` 建；存档的计划与清单没有任何关联。

**落法**：`submitPlan` 解析 `- [ ]` / `- [x]` 行，经 `TodoTools.seedFromPlan`（复用 parse 的校验）调 `TodoStore.replace` 落库；工具结果以「任务清单」开头，并把工具名加进 `HiMateService` 的 todo 事件透出条件，前端任务轨立即出现。不靠模型「记得」再建一次清单。

### T4. 完成闸门：清单未完成不收尾（源：dsh `agent/turn-stopping` + goal-round-driver + `blockedAfterConsecutiveRounds`）

**dsh 做法**：轮次想收工时可被否决再跑一步；goal 驱动器在 agent 空闲且目标未完成时再开一轮；模型自报受阻要同一条件连续 3 轮才被接受。

**himate 现状**：续跑只在出错时触发；Stop 钩子仅通知、异步，且只在用户配了钩子时才跑。

**落法**：
1. `HiMateService.finishComplete` 里、插话闸之后、`done` 之前加闸：阶段为 `execute` 且当前批清单有 `pending` / `in_progress` 项 → 续跑一段。
2. 续跑消息（以「继续当前任务」开头，命中 `isResumeLike` 以继承任务链目标）：「继续当前任务。任务清单还有 N 项未完成：<前 3 条>。继续执行；若剩余项需要我决定或确实受阻，请更新清单（改写为受阻说明或删除）后再结束。」——让模型把「做不了」落到清单上，闸门据此放行。
3. 两条上限：① 无进展即停——续跑前对清单做摘要（id + status + content），与上次闸门续跑时相同则不再续，记 `resume_blocker`「清单连续两段无进展，停手交人工」；② 每条任务链最多续 5 段（`agent.plan.gate-max-continuations`，默认 5）。段号沿用既有序列，20 段硬上限仍在。
4. 前后端：新增错误码 `TODOS_PENDING`，载荷带 `autoResume` 与 `resumeMessage`；`useSSE.ts` 白名单加入该码（上限同 5）；`scheduleBackendAutoResume` 加带自定义消息的重载，前端不在线时 3 秒后兜底。
5. 用户发新消息（非续跑）即视为新任务链，闸门状态重置；用户叫停照旧不自动重启；预算耗尽仍由既有 `auto-resume` 开关决定。

### T5. 委派引导与并行进行中（源：dsh `tool:subagent` 指引 + `allowParallelInProgress`）

**dsh 做法**：委派工具共享一段系统指引——独立的委派放同一条消息一起启动、运行期间继续干别的、集成方复核 diff 并跑测试；允许多条任务同时进行中；并发上限 8、深度 1。

**himate 现状**：只有工具描述，craft 档无使用引导；`todoWrite` 强制「同一时刻只能有一条 in_progress」——并行派了三个子代理却只许一条进行中，引导自相矛盾。

**落法**：
1. `execute` 阶段注入里加委派指引（见下）。
2. `TodoTools.parse` 的进行中上限从 1 改为可配（默认 4），描述文案同步。
3. 不做嵌套子代理：himate 现在就是深度 1，与 dsh 默认一致。

```
【执行计划】<planPath>（已批准）。按清单逐项执行：开工标 in_progress，完成并验证后标 completed。
清单里相互独立、主要是阅读检索或成块实现的条目，在同一条回复里一起派给子代理
（Task / spawnReadonlyAgent / spawnWritableAgent）；主线程留给需要上下文连续性的决策和最终集成，
负责集成的一方要复核 diff 并跑相关测试。剩余项需要用户决定或确实受阻时，在清单里改写该项说明原因，再收尾。
```

### T6. 瞬态重试策略升级（源：dsh `llm-retry`）

**dsh 做法**：默认 5 次、指数退避封顶（500ms → 10s）、对称抖动、读 `Retry-After`、按步骤计数、重试先落事件再等待。

**himate 现状**：`SelfHealingStreamingChatModel` 重试 2 次、线性退避（500ms、1000ms）、不读 `Retry-After`；耗尽后以「继续当前任务」开新段，固定 3 秒延迟，前端上限 3 段，每失败一轮吃掉 1 段且续跑气泡进历史。

**落法**：
1. 退避改指数封顶：`base × 2^(n-1)`，上限 `agent.llm.backoff-max-ms`（默认 30000），加 ±10% 抖动；次数 `agent.llm.transient-retries`（默认 4，合计约 7.5 秒）。让短时抖动在步骤内消化，续跑段数留给真正的预算耗尽。
2. `Retry-After`：`LlmResponseHeaders.capture` 顺带截 `retry-after`（秒数或 HTTP-date）；`StreamErrorClassifier` 判为 RATE_LIMIT 时取用，封顶 2 倍退避上限。
3. 可见性：SelfHealing 加重试观察者登记表（按会话 id，流开工登记、收尾摘除，同 `setConfirmNotifier` 的挂法）→ `sendProcess("llm-retry", {attempt, backoffMs, code})`，前端过程区显示「上游限流，N 秒后重试」。
4. 不做 `always` 无上限模式。

## 看过不借鉴（防止将来重翻）

- **`always` 无上限重试**：鉴权失败、欠费这类永久性错误也会一直重试且每次计费，dsh 自己的说明都写由部署方负责。himate 无人值守场景不设这个口子。
- **用纯建议的重复调用提醒替代硬熔断**：dsh 的 repeat-tool-reminder 只提醒不拦；himate 的 `ToolRepetitionGuard` 提醒 + 硬熔断更严，更适合无人值守。
- **Agent Teams（多 agent 共享任务 DAG）**：himate 是个人单助手，过重。
- **独立评估器认证「任务完成」**：dsh 自己也没做（「评估器支持的认证仍暂缓」），完成判据先用机械的清单状态。
- **计划模式靠移除工具来约束**：两边都选择工具目录不变、调用时读状态，himate 无需改动。
- **委派不阻塞 + 完成通知唤起新轮**：方向对，但本期不做，见 T7。

## 步骤（评审后定版）

### 阶段 1：T1+T2+T3（同一条链，后端，不动前端）
1. `WorkStageService` + `PlanFirstHeuristic` + 规则单测（正反样例各 ≥10 条，样例可从 messages 表抽真实历史消息校准）
2. `PlanSubmitTools`：校验、存档抽取、清单落库、审批开关；`writeDenial` 接入三处门
3. `baseTransformers` 阶段注入与两段指引文案
4. 测试：`WorkStageServiceTest`、`PlanFirstHeuristicTest`、`PlanSubmitToolsTest`（新）；`PlanArchiveServiceTest`、`TodoToolsTest`、`ChatModeServiceTest`、`ScoutWritableGateTest`（补）
5. 提交拆两条：`feat(plan): 回合级工作阶段与规则判定`、`feat(plan): submitPlan 计划出口与清单落库`

### 阶段 2：T4 完成闸门
1. `finishComplete` 加闸与两条上限；`scheduleBackendAutoResume` 自定义消息重载
2. `useSSE.ts` 白名单加 `TODOS_PENDING`
3. 测试：`BackendAutoResumeRulesTest`（补：有未完成项才续、无进展即停、达上限停手、用户叫停不重启）；`useSSE.autoResumeClaimed.test.ts`（补）
4. 提交：`feat(plan): 清单未完成不收尾的完成闸门`

### 阶段 3：T5 委派指引与并行进行中
1. `execute` 阶段注入加委派指引；`TodoTools.parse` 上限可配
2. 测试：`TodoToolsTest`（补：上限内通过、超限报错文案）
3. 提交：`feat(plan): 执行阶段委派指引与并行进行中`

### 阶段 4：T6 重试升级
1. 指数退避 + 抖动 + 次数与上限配置（`AgentTuningSettings`）
2. `Retry-After` 截获与取用（先过核验项 1）
3. 重试事件与前端提示行
4. 测试：`SelfHealingStreamingChatModelTest`（补：退避序列、抖动边界、Retry-After 取用与封顶）、`StreamErrorClassifierTest`（补）
5. 提交：`feat(llm): 瞬态重试指数退避与 Retry-After`

### 阶段 5（P2，缓做）
- **T7 非阻塞子代理**：委派后立即返回，完成后经插话队列或后端续跑唤醒主线程。单出 plan，前置是阶段 2 的闸门与自定义续跑消息通道。
- **T8 todo 过时提醒**：当前批有未完成项且距上次 `todoWrite` 超过 N 个工具轮时注入一次提醒（dsh 默认关、64 步）。阶段 1 上线后按实际需要决定。

## 核验项结论（2026-12-26 已核）

1. **非 2xx 响应头拿不到 → `Retry-After` 未做。** 反编译 `langchain4j-http-client-jdk` 1.18.0 确认：`JdkHttpClient` 在非 2xx 时直接 `new HttpException(statusCode, body)` 并调 `onError`，不触发 `onOpen`，异常对象也不带响应头；`StopCapableHttpClient` 的响应头捕获点（同步 `execute` 的返回值、流式的 `onOpen`）都只在 2xx 路径上。要拿到它，得在 JDK 客户端那一层再包一份 `java.net.http.HttpClient`（纯委托约 150 行，且只覆盖默认 JDK 链路、不覆盖 HQAI 链路）——改动面是所有 LLM 调用共用的传输层，本期不做。日后若要做，从 `StopCapableHttpClientBuilder` 的 JDK `HttpClient.Builder` 包装入手。
2. **SelfHealing 能拿到会话归属（已落地）。** `SelfHealingStreamingChatModel.chat` 入口与 transformer 的 `armCurrent` 同线程顺序执行，此刻归属已置位、尚未被 HttpClient 入口消费；新增 `LlmStreamCancellation.peekArmed()`（只读不消费）在此处取会话 id，存入 handler 供重试时推事件。
3. **`auto-resume` 默认 false**（`application.yml` 的 `AGENT_TOOL_AUTO_RESUME`），闸门另用 `agent.plan.completion-gate`，互不叠加。
4. **规则阈值未校准**（未做）：需用真实历史消息回放看误判率，见上方「未做的验证」。

## 验证闭环

- 编码中：定向单测，`mvn test -Dtest='XxxTest' -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`；编译 `mvn -q compile`（Checkstyle）
- 前端：`cd frontend && npm run build`；新增提示行须适配全部 10 套主题、只用令牌
- 实机场景（走现有 dev 链路，界面由师兄在浏览器面板登录）：
  1. 复杂任务 → 自动进 plan → `submitPlan` → 执行 → 闸门续跑到清单清空
  2. 琐碎任务 → 零额外开销（不进 plan、不注入）
  3. 做到一半受阻 → 模型改写清单后闸门放行
  4. 清单两段不变 → 停手并提示用户
  5. 用户叫停 → 不自动重启
  6. 人工制造 429 + `Retry-After` → 步骤内退避重试、过程区可见
- 发版前全量照旧

## 风险

1. **规则误判**：误判进 plan 只多一个工具轮；漏判由模型自判兜底；总开关可关。
2. **计划自动放行**：计划未经人看就执行。写操作的既有确认卡不受影响；提供 `require-approval` 开关。
3. **闸门与「向用户提问后收尾」冲突**：续跑消息明确要求把「需用户决定」写进清单；无进展即停保证最多多跑一段。
4. **闸门续跑烧钱**：两条上限 + 既有 20 段硬上限；只对有清单的任务生效。
5. **进行中上限放宽**：任务轨会同时出现多条进行中，默认 4，文案引导每路委派一条。
6. **构造器参数**：`AssistantRegistry` / `HiMateService` 构造器参数已很多，新服务与工具一律字段注入（同 scoutTools），别加构造参数破坏测试构造点。
7. **并行开发**：动手前后 `git status`，只提交自己 diff。当前工作区有另一会话的前端样式改动，本 plan 的前端改动只动 `useSSE.ts` 与一处提示行。
8. **回滚**：各阶段各自独立 commit，单 revert 即回（实际提交数多于阶段数：陈旧测试修复与设置页接入各自单独成提交）。

## 来源索引（复查用）

**dsh**（均在 D:\code\deepseek-harness 下）
- `docs/subsystems/plan.zh.md`、`packages/plan/plan-mode/README.zh.md`：计划模式与 `exit_plan_mode`
- `packages/bundle/base/cordis.patch.yml`：计划指引全文（约 370–384 行）、repeat-tool-reminder 配置（约 482–492 行）
- `packages/todo/tool-todo/README.zh.md`：整表替换、过时提醒模板
- `packages/subagent/tool-subagent/README.zh.md`：委派指引文本（约 176–180 行）
- `packages/goal/goal-round-driver/README.zh.md`、`packages/goal/tool-goal/README.zh.md`：空闲续轮、`blockedAfterConsecutiveRounds`
- `packages/llm/llm/src/retry-policy.ts`、`packages/llm/llm-retry/src/index.ts`：重试策略与退避公式

**himate 落点**（行号为 2026-12-26 时的大致位置）
- `chat/ChatModeService.java`：粘滞模式、`readOnly` / `denial`
- `chat/PlanArchiveService.java`：计划存档、`MIN_PLAN_CHARS`
- `tools/TodoTools.java`（`parse` 的进行中校验、`promptSection`）、`db/TodoStore.java`（`replace`、批次）
- `service/AssistantRegistry.java`：`baseTransformers`（约 780–826 行，任务锚点 / 清单回灌 / 模式锚点）
- `service/HiMateService.java`：`streamToken` 开工（约 2342–2351 行）、todo 事件透出条件（约 2515 行）、`finishComplete`（约 2279–2340 行）、`scheduleBackendAutoResume`（约 3003 行）
- 门：`tools/FileTools.java`（约 159 行）、`tools/ShellTools.java`（约 120 行）、`agent/scout/ScoutService.java`（约 520 行）
- `llm/SelfHealingStreamingChatModel.java`（常量约 39–45 行、空响应重试约 154–166 行）、`llm/LlmResponseHeaders.java`、`llm/StreamErrorClassifier.java`
- `config/AgentTuningSettings.java`：运行参数（env 默认值 + 数据库覆盖）
- 前端：`frontend/src/hooks/useSSE.ts`（约 598–618 行，续跑白名单）、`frontend/src/components/Chat/PlanExecPanel.tsx`
