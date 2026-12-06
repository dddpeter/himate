# PLAN-LONG-TASK：长任务分段续跑 + 工具轮数预算 + steer 前端优化

> 2026-12-06 立项。状态：**已实施**（与 SESSION-REVIEW 合并执行完毕，后端全量 567 绿 + 前端 build 绿）。
> 提交链：8c5a371(docs 改名) → 39c2a9a(安全加固) → 3ed3a52(readFile 分页) → 17874db(StreamFinale) → 1caa751(流生命周期) → 5a9ff5a(预算配置化) → 563f0cc(BUDGET_EXHAUSTED) → 4c1ae7a(压缩安全) → aa30079(前端合并批) → 1e7d0bd(docs 同步)。
> 待办：~~真模型 E2E 冒烟~~（2026-12-06 已完成，见下）；发版随下次 /himate-desktop-deploy。
>
> **E2E 冒烟记录（2026-12-06，dev 实例真模型）**：
> - 超预算任务：评审类多步任务触发 BUDGET_EXHAUSTED 气泡带「继续」→ 点继续从已保留进度接着做，未重跑 git log/git show 同批提交（agent_turns.rounds 连续累加可证）；
> - 自动续跑：设置开启后段计数自动补发「继续」，chip「自动续跑 · 第 N 段」渲染正常，达 5 段上限停手；
> - steer 全链路：busy 发插话 → 「已插话」徽章 → 下一轮「已注入 · 第 N 轮」；插话失败（非 NO_ACTIVE_STREAM）行内提示不再打断重发；
> - 轮 chip「轮 X/Y」与 progress 事件 roundsUsed/roundsMax 一致。

## 一、背景与诊断（DB 实锤）

生产库 `D:\apps\himate\data\db\himate.db` 会话 `1796453088240-f3sfmq`（打招呼问候）尾部 4 连败：

| 时间 | 输入 | 结果 |
|---|---|---|
| 15:27 | 评审今天himate的代码修改 | 13 轮烧满 → FAILED，38s |
| 15:43 | 继续（测试其他问题） | 13 轮 → FAILED |
| 15:44 | 继续 | 121s，13 轮 → FAILED；**第 108s COMPACT 中途触发**（84 条消息 est 22023，贴 24k 阈值） |
| 15:47 | 继续 | 13 轮 → FAILED |

任务本身=评审 7 个提交（7ef4f26/5d6c527/00196f4/f1e1750/2be9387/2472262/82f68dd），逐提交逐文件 `git show`，shell_history 438~462 全程可证：**合理需求 20+ 轮**。

**doom loop 三层根因**：

1. **预算按单条用户消息计**——`.maxToolCallingRoundTrips(12)`（`AssistantRegistry` 4 处硬编码；langchain4j 1.18.0 框架默认 100），每次"继续"重开 12 轮，数学上跑不完。
2. **续跑没续上进度**——每个新 turn 模型重复跑 `git log`/`git show` 同批提交，进度没留在工作态。
3. **COMPACT 在工具循环中间触发且摘要丢当前任务**——`AutoCompactingChatMemory.add()` 尾部同步触发（最多阻塞 120s）；摘要只覆盖首块+末 3 块（`MAX_SUMMARY_CHUNKS=4`，中间块只归档），实测摘要只写了上一任务（MCP 导入）→ 模型失忆从头再来。

**关键可行性事实**：langchain4j 1.18.0 `ToolService` 超限检查在循环顶部，第 12 轮的工具结果已完整写入记忆（序列无悬挂）——**"继续"续跑天然可行，无需记忆手术**。

**前端实锤 bug**（steer 相关）：

- 「已插话」标记是死代码：`MessageItem.tsx:297` 角色判反（`!isUser` 但 `interjected` 标在 user 消息上），且 `chatStore.addMessage` 字面量根本没拷贝该字段。
- 插话失败静默降级成**打断重发**：`InputArea.send()` 插话失败（REQUEST_FAILED 等）落入普通发送路径，busy 下该路径 abort 当前流 + POST cancel。

**用户拍板的决策**：

- 预算耗尽 → **自动续跑但可关**（设置开关，默认关；关=提示气泡+手动继续）。
- steer 三项全做：排队可见 / 注入时机透明 / 发送即插话入口提示。

**总体方案取向**：自动续跑走**前端驱动**（后端只发 `BUDGET_EXHAUSTED` 结构化错误，前端按设置自动补发"继续"），避开后端无头 SseEmitter 的复杂度，复用手动续跑路径。

## 二、后端改动

### 1. 轮数预算配置化（AssistantRegistry.java 4 处 12 → 配置）

- `AgentTuningSettings`（config 包，照 `saveResearchMaxSearches` L126-132 模式）加 3 个 app_config 键：
  - `agent.tool.chat-round-trips`（默认 **15**）
  - `agent.tool.research-round-trips`（默认 **25**，DB 实测需求下界 20+）
  - `agent.tool.auto-resume`（默认 false）
  - save 方法带范围校验（轮数 1~100）
- `buildSync`/`buildStream` 4 处（L315/326/348/361）改 `builder.maxToolCallingRoundTrips(tuning.maxRoundTripsFor(family))`
- `RuntimeController` agent-tuning GET/PUT（L52-85）payload 加 3 字段；**PUT 保存轮数后调 `registry.invalidateAllProfiles()`**（assistant 按 builder 参数缓存 L88；auto-resume 是流时读取，不需重建）
- 前端 `AgentTuningDto`（client.ts L929 附近）+ SettingsRuntimeTab 卡片：两个数字输入 + 一个开关
- ⚠️ `AssistantRegistryTest` 手工构造 AgentTuningSettings（L98-99），加构造参数会破，同步改测试

### 2. BUDGET_EXHAUSTED 结构化错误（HiMateService.onError L962-989）

- 新增分类器：照 `MessageSanitizer.isMessageParamError`（L194-220，cause 链走 10 层）写 `isRoundTripExhausted`，匹配 "exceeded" + "tool calling round trips"
- onError 命中 → `SseEvent.error("本轮工具轮数预算已用完（N 轮），已完成进度已保留，发送「继续」接着做", "BUDGET_EXHAUSTED", raw)`，payload 携带 rounds（`roundTracker.current`）+ progress 快照；仍走 `turnStore.finishTurn(FAILED, raw)`
- **插话条件保留**：finisher（L843-864）的 `clearInterjections`（L853）改条件跳过——budget-exhausted 时不清；`streamToken` 新 turn 开头加守卫：队列非空且新消息不以「继续」开头 → 清空（防弃任务后旧插话污染后续任务）

### 3. 压缩安全（AutoCompactingChatMemory.java）

- **当前轮强制保留**：`doCompact` 的 `recentStart`（L102-109）改为 `min(recentStart, 最后一条 UserMessage 索引)`——当前 turn 全部原样保留不进摘要区；thrash 守卫：受保护区自身 ≥ 阈值时跳过本轮压缩（防反复 LLM 摘要调用）
- **任务注入摘要**：加 `setCurrentTaskSupplier(Supplier<String>)`（照 `setCompactionListener` L254-260 模式），`HiMateService.createHub`（L748）接线 → `AgentTurnStore.findActiveBySession(sessionId).userMessage()`；`summaryMessage`（L395-401）前缀「【进行中的任务】」注入——直接治"摘要写了上一任务"
- 中间块跳过（MAX_SUMMARY_CHUNKS=4）不动：任务连续性已由注入解决，记录在案

### 4. readFile 默认分页（FileTools.java L158）

`maxLines == null ? Integer.MAX_VALUE` → 默认 **600 行**；`@Tool` 描述补"默认分段读"。尾部续读提示（L194）机制现成。

### 5. progress 事件加轮数（SseEvent + HiMateService.onToolExecuted L931-952）

payload 加 `roundsUsed/roundsMax`（roundTracker.current + tuning 按 family 取值）——前端画「轮 X/Y」chip。

## 三、前端改动

### 6. steer 三项（InputArea.tsx / chatStore.ts / MessageItem.tsx）

- **修死标记**：MessageItem.tsx L297 `!isUser &&` → `isUser &&`（CSS 注释 L630 证明意图就是用户气泡）；`addMessage` 字面量（chatStore L549-577）补 `interjected/interjectedRound`；**`mergeMessages`（L273-298）元数据合并同步补**——不补就重演静默丢失
- **注入时机透明**：interject 成功记录 per-session `{messageId, round}`；`round` 事件到达且 ≥ 该轮 → 标记 consumed，徽章「已插话」→「已注入 · 第 N 轮」
- **入口提示**：currentBusy 时 placeholder「生成中——发送即插话，不打断当前任务」+ 发送按钮插话态样式（token 配色）
- **失败不再静默打断**：send()（L211-259）插话分支 `REQUEST_FAILED`/HTTP 错误 → 行内提示，不落入 abort+cancel 重发路径；仅 `NO_ACTIVE_STREAM` 保留降级为普通发送（流可能刚好结束）

### 7. 预算耗尽 UX + 自动续跑（前端驱动）

- `ERROR_HINTS` 加 BUDGET_EXHAUSTED 文案；**不进 RETRYABLE_CODES**（重试=从头再来正是要消灭的行为）；ErrorBlock 加「继续」按钮 → quick-send 派发'继续'（流已结束不 busy，现有通道直接可用）
- 自动续跑：收到 BUDGET_EXHAUSTED && 设置开 && 段计数 <5 → 延迟自动补发'继续'，消息标 `autoResume: true` 渲染成弱样式 chip「自动续跑 · 第 N 段」；手动发送/切会话重置计数；达上限停手提示手动继续
- ToolTrace 头部 chip 行（L141-156 现有搜索/抓取 chip 模式）加「轮 X/Y」

## 四、测试与验证

- 后端单测：
  - `AssistantRegistryTest`：预算按 family 取值（默认 15/25）+ 修 AgentTuningSettings 构造
  - 新增流式超限测试：always-request-tool 模型 + `maxRoundTrips=2`，断言 TokenStream onError 收到 exceeded 错误（照 AssistantRegistryTest 的 doAnswer 流驱动模式）
  - `isRoundTripExhausted` 单测（含包裹异常链）
  - `AutoCompactingChatMemoryTest`：当前轮保留 / 任务注入摘要提示词 / thrash 守卫（FakeSummaryModel 断言）
- 命令：`cd backend && mvn test -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`；前端 `cd frontend && npm run build`
- E2E（dev 实例真模型）：发一个会超预算的多步任务 → 轮 chip 走到上限 → BUDGET_EXHAUSTED 气泡带「继续」→ 点继续验证**不从头重来**；开自动续跑复测自动分段；steer 全链路（busy 发插话 → 徽章 → 下一轮变已注入；失败路径不再打断）
- 动手前查 `git status`（并行会话纪律）

## 五、提交拆分（中文 conventional commits）

1. `feat(backend)` 轮数预算配置化（AgentTuningSettings + RuntimeController + AssistantRegistry）
2. `fix(chat)` BUDGET_EXHAUSTED 结构化 + 插话条件保留
3. `fix(memory)` 压缩保护当前轮 + 进行中任务注入摘要
4. `fix(tools)` readFile 默认分页
5. `feat(web)` steer 三项修复 + 预算续跑 UX
6. `docs` README/ARCHITECTURE 同步（SSE 新 code、progress 新字段、agent-tuning 新键、文件工具行为）

## 六、不做（记录在案）

- 系统提示词评审策略引导（大 diff 优先读现成 diff 文件等）——后续迭代
- quick-send busy 时转插话（模板/横幅生成中不可插话）
- ShellHistoryStore 会话列
- 压缩 MAX_SUMMARY_CHUNKS 调整
- 后端驱动的自动续跑（无头流复杂度，前端驱动已覆盖个人 agent 场景；唯一盲区=窗口全关时不会自动续）

## 七、发版

随下次发版生效（0.2.15，另行点名走 `/himate-desktop-deploy`）。
