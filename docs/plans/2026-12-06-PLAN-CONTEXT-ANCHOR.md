# 上下文丢失系统性修复计划：目标锚定 + 驱逐有序 + 读取纪律

- 日期：2026-12-06
- 事故会话：「绘制软件开发完整历程时间线图」（`1796549836688-pewgnd`，DB 实证见下）
- 前序：`2026-12-06-compaction-doom-loop-fix.md`（阈值挂钩窗口/指数退避/流式摘要已落地）——本计划是其「非目标」中预留的「旧工具结果占位裁剪」正式立项，并在此基础上补齐目标锚定与续跑简报
- 状态：已实施（`69c3814` 占位降级三件套、`7dd1f35` 目标锚定+续跑简报、`a31771d` 读取纪律三件套）

## 一、事故复盘（DB 实证，memory_checkpoints + messages + agent_turns 三表交叉）

现象：用户请求「现在画一张技术图，说明本软件的完整的开发历程」→ turn1 烧 81 轮 readFile → BUDGET_EXHAUSTED → 自动续跑 turn2 → 用户得到一份「规划文档全景」文字报告，绘图目标消失 → 用户手工纠偏「其实我是想让你绘图，你还记得吗？」→ turn3 模型靠 recallHistory/memory_recall 考古找意图。

因果链：

1. **turn1（17:37-17:41，81 轮/预算 80）**：意图理解完全正确（thinking 内有完整计划：SVG 时间线落盘 `D:\data\files`），但执行失控——80 轮里 ~75 轮 readFile 以 40 行一段啃 12 份规划文档，r49-80 起原地重读同批文件；全程 **0 次压缩**（真实 token 23K→126K）。
2. **0 次压缩的根因（D4）**：`CHARS_PER_TOKEN=4` 对中文偏乐观 ~2.5 倍，阈值 0.6×128K=76.8K 是估算单位 ≈ 真实 150K+——**压缩阈值在真实窗口爆掉前根本够不着**。
3. **turn2（17:41-17:47，42 轮）**：携 127K 真实 token 全量历史进场，同时越过两条线：消息数 >200 → 硬裁开闸（`HARD_MAX_MESSAGES` 只认条数，无冷却无上限）；估算越过阈值 → 摘要开始尝试但**全失败**（120s 总限 vs ~30 万字符输入），退避 60s→2m→4m…。
4. **意图蒸发（D2）**：17:41:37 第一刀硬裁恰好裁掉最旧 1 条 = 13 token = 用户原始意图消息。49 连硬裁全裁「最旧最小」，大工具输出全保留 → est 永压不到阈值 → 摘要重试永不成功 → **死亡螺旋**。被裁内容窗口内零留痕（无 tombstone），唯一找回通道 recallHistory 无任何线索提示。
5. **目标漂移（D1+D5）**：turn2 模型视野里只剩「读文件→读文件→继续」，于是把 12 份文档又通读一遍（readFile 无会话内已读追踪，无去重提示），输出文档摘要报告交差。唯一的目标防线 `currentTaskSupplier` 取活跃 turn 的 `userMessage()`——自动续跑时恰好是「继续」二字。
6. **续跑无简报（D1）**：自动续跑是纯前端补发裸「继续」（`autoResumeSegment` 只在前端本地，不进后端 payload），后端零目标/进度注入，系统提示词五段式无任务段、无预算段（模型根本不知道轮数预算存在）。

代价：3 个 turn 共 135 轮、~500 次 LLM 调用（inputTokens 累计 >15M）、14 分钟黑盒（摘要失败无任何落库痕迹）、任务失败需用户手工纠偏。

## 二、根因分层

| # | 缺陷 | 关键位置 |
|---|---|---|
| D1 | 目标无锚：目标只活在最脆弱的位置（第一条 user 消息），续跑零注入 | `HiMateService.java:965-968`、`useSSE.ts:320-333`、`HiMateAssistant` 五段式 |
| D2 | 驱逐无序：硬裁/摘要双轨脱节，硬裁「裁旧留大」+ 零留痕 | `AutoCompactingChatMemory.java:250,366-376` |
| D3 | 摘要必败螺旋：大输入必超时 + 失败不落库不通知 | `SUMMARY_TIMEOUT_MS/SUMMARY_INPUT_CHARS`、失败路径只 log |
| D4 | 估算失真：中文偏乐观 2.5 倍，阈值永不触发 | `estimateTokens` :758-764 |
| D5 | 读取无纪律：无已读追踪、预算对模型不可见 | `FileTools.readBefore`（只防盲写）、`HiMateAssistant.LIMITS` |

**设计原则**：上下文窗口必须永远承载三样东西——**任务目标**（免疫驱逐）、**已完成地图**、**被驱逐内容的线索**（recallHistory 可找回）。五层防线，每层独立有效，叠加纵深防御。

## 三、修复项设计

### L0 估算校准（一切阈值的前提）

`estimateTokens` + `ChatMessageText`（现只返回长度）改为字符级统计：CJK 码位（0x4E00-0x9FFF、0x3400-0x4DBF、0x3000-0x303F、0xFF00-0xFFEF 全角等）计 ~1 token/字（真实 ~0.6，方向保守高估），其余 4 字符 1 token。阈值 0.6×contextWindow 的生效点从「真实 150K+」拉回「真实 ~0.5×窗口」——压缩真正提前于窗口爆炸。复核现有锁定估算数字的测试。

### L1 占位降级（治死亡螺旋核心；纯本地、无模型依赖；即前序计划的「占位裁剪」立项）

`add()` CAS 循环内、与 hardTrim 同位置：

- **触发**：`est_tokens > contextWindow × 0.85`（新，HARD_RATIO）或条数 >200（保留现硬裁线）。
- **动作**：候选 = 当前回合（最后一条 UserMessage 之后）以外的 `ToolExecutionResultMessage`，按单条 est token 降序逐个降级——**消息槽保留**，正文本体替换为一行占位 `[工具输出约 N 字符已归档为检查点 #seq，需要原文时调用 recallHistory 检索]`。UserMessage、摘要消息（`SUMMARY_HEAD` 开头）、AiMessage（工具调用请求，须与结果配对）一律不占位。一次降级降够（est ≤ 0.6×窗口），不每 add 重触。
- **归档**：一次降级写一行检查点，新 kind `DEGRADE`，原文存 messages 列（复用现有 `archive`）。
- **兜底**：降级后仍超限 → 现有 hardTrim 兜底，删除序改「非 user 消息优先」，UserMessage 永不整删。
- **打破螺旋的闭环**：降级不依赖摘要成功，且把摘要重试的输入大幅缩小 → 摘要成功率回升 → est 持续可控。
- **留痕**：占位文本本身即 tombstone（含检查点号与 recallHistory 指引），模型知道丢过内容、知道怎么找回。
- 配套：`HiMateAssistant.MEMORY_GUIDE` 补「工具输出可能被归档为检查点，需要原文时调用 recallHistory」；`HistoryRecallTools.listCheckpoints` 为新 kind 加标签。

### L2 摘要管线加固

- **部分摘要**：流式超时 cancel 时若已累积 ≥200 字，采用部分文本+尾注「（摘要不完整，原文在检查点）」，不全盘作废。
- **失败落库**：摘要失败写一行 `COMPACT_FAIL` 检查点（summary 存错误摘要与输入规模）——诊断不再黑盒（SSE notice 通道已有 compaction_failed）。
- **分块微调**：`SUMMARY_INPUT_CHARS` 60K→30K、`MAX_SUMMARY_CHUNKS` 4→6（配合 L1 后旧区更小，单块输入小一个量级，成功率大增）。

### L3 任务目标锚定（双通道，免疫一切驱逐）

- `AgentTurnStore` 加 `task_goal` 列（ALTER TABLE 补列 + 建表同步）：`startTurn` 时若 isResumeLike（前端透传 `autoResumeSegment`，或消息以「继续/继续当前任务」开头）且 30 分钟内存在终态 turn → 继承其 `task_goal`（null 回退其 `user_message`），否则 goal = 本次消息。
- **每轮出站注入**：`baseTransformers` 追加 taskAnchor——读 turnStore 最新 goal，非空则 `appendSystemSection`「【当前任务】<goal>——长任务/续跑时以此为纲勿偏离；工具轮数预算有限，过半请收敛产出，阶段性成果尽早落盘」。每轮重建（会话键表模式，ThreadLocal 坑已修），天然免疫窗口裁剪。
- `currentTaskSupplier` 改读 `task_goal`（修「继续」顶掉目标 bug）。

### L4 续跑简报

- BUDGET_EXHAUSTED error extras 加 `resumeGoal`（goal 截 200 字）→ 前端自动续跑发送「继续当前任务：<goal>」替代裸「继续」（进 ChatMemory，模型直接可见）；前端 streamChat payload 加传 `autoResumeSegment`；后端 `ChatRequest` DTO 加同名字段。
- 修 `application.yml` 过时注释（「前端最多续 5 段」→ 20）。

### L5 读取纪律（治源头）

- `FileTools.readFile`：`readBefore` 升级为区间记录，返回尾部追加「⚠ 本会话此前已读取第 X–Y 行」（文件 mtime 未变才提示）；提示级不硬阻断。
- `HiMateAssistant.LIMITS` 加预算感知句（轮数预算存在、过半收敛、先落盘中间产物再补充研究）。
- 轮数过半 notice：roundTracker 回调跨 50%/80% 时经 hub 发 notice（复用现有 notice 通道）。

## 四、目标与非目标

目标：上述 L0-L5 全部落地，配套单测，全量绿。

非目标（明确不做，留后续）：
- agents-flex 完整快照/乐观锁/恢复游标——`task_goal` + `resumeGoal` 已是第一步，完整方案等真实需求。
- 压缩异步化（现同步限时 120s 是有意取舍，L1 后压力大幅降低）。
- 专用便宜摘要模型（profile 可配，暂不加第二档案逻辑）。
- 发版部署：另走 himate-desktop-deploy 流程。

## 五、测试与验证

新增单测：
- `AutoCompactingChatMemoryTest`：CJK 估算数值断言；占位降级触发/候选选择/工具配对完好/占位文本含检查点指引；降级后 est 达标且不每 add 重触；UserMessage 永不被整删；部分摘要（流式超时取已收文本）；COMPACT_FAIL 落库。
- `AgentTurnStoreTest`：goal 继承链（继续→继承原始目标；新指令→重置）。
- `FileToolsTest`：重复读提示；mtime 变化后不提示。
- `AssistantRegistryTest`：taskAnchor 每轮注入且 goal 更新生效。

端到端（部署后）：
1. 全量 `mvn test -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target` 绿；`cd frontend && npm run build` 绿。
2. 复现长任务：新会话发「画一张本软件开发历程时间线图」类任务，验证压缩提前触发、DEGRADE/COMPACT 检查点出现（而非纯 HARD_TRIM 流）、recallHistory 能找回被归档原文、自动续跑消息带「继续当前任务：<goal>」、最终产出 SVG 而非文档报告。
