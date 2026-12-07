# 记忆压缩死循环与幽灵流失明修复计划

- 日期：2026-12-06
- 事故会话：「打招呼问候」（`1796453088240-f3sfmq`，DB 实证见下）
- 状态：已实施（`2b115a9` 阈值挂钩窗口/指数退避、`011a107` 流式保活）

## 一、事故复盘（DB + 日志交叉验证）

现象：会话回合 14 分钟无终态，UI 冻结「25 轮 + (回复为空)」装作已结束，最终 14:03:20 被 langchain4j 框架的 80 轮硬上限以异常切断（`exceeded 80 tool calling round trips`），app 预算表却只记到 26/80。

因果链（时间线）：

1. 用户消息到达时窗口 63410 tok ≥ 阈值 24000，`compactIfNeeded()` 在 `add()` 内同步压缩，摘要调用 120s 超时（13:49:24→13:51:24，挡住首个模型请求 2 分钟）。
2. 13:54:22 SSE 300s 异步超时 → `abortStream` → detach 摘掉 hub + roundTracker + 压缩监听等全部挂件；幽灵流按设计继续跑。
3. 前端 `joinStream` 重连时 hub 已被摘 → 直接收到 `done` → **UI 从此冻结**，用户看到「没结束、空回复」。
4. 幽灵流失去轮次追踪（tracker 已摘，bump 静默归零）：`agent_turns.rounds` 冻结在 26，框架内部计数独自烧到 80 才抛错——预算表全失真。
5. 全程压缩每 ~3 分钟超时一次死循环：压缩 #7 成功后（200→94 条，63410→34720 tok），下一次压缩的摘要区切到「上一条摘要 + 此前失败回合的 43 条富消息」上（≥500 tok 防抖线，真实摘要调用发起），而 GLM 同步大输入 120s 必超时（主对话流式 2s 即回）+ 固定 60s 退避 → 同一富区反复失败重试，直到 turn 被框架计数掐断。叠加根因：24K 固定阈值对 128K 窗口的 GLM-5.3 形同虚设——63K 的事故窗口本不该触发任何压缩。

代价：26+ 轮 × 85k 输入 tok ≈ 2.2M+（框架计数 80，实际更多）、6+ 次失败摘要大调用、turn 线程 2/3 时间 blocked、用户等 14 分钟得到空回复。

## 二、目标与非目标

目标（后端五项修复，见下）：
0. 压缩阈值动态挂钩所选模型的 contextWindow（×0.6），无窗口档案回退现有默认——事故窗口在真实模型容量下本不该触发压缩。
1. 摘要失败指数退避（60s 起步封顶 30 分钟）+ 摘要区收敛双闸（防抖 + 仅旧摘要跳过），切断反复失败重试与摘要空转。
2. 摘要区只含旧摘要消息时跳过（不反复摘要摘要）。
3. 压缩摘要调用改走流式模型（GLM 同步大输入是超时主因，流式实测 2s 级）。
4. SSE 超时 detach 后幽灵流的轮次追踪、观看窗口、确认通知、任务供给**全部保活**，自然收尾时才统一清理。

非目标（明确不做，留后续）：
- 当前回合内旧工具结果的占位裁剪（治保留区超阈值后 85k 输入/轮的 token 消耗）——涉及工具序列配对安全，单独立项。
- 前端改动：修复 4 落地后「joinStream 秒收 done 导致的冻结」从根上消失，前端无需动。
- 发版部署：另走 himate-desktop-deploy 流程。

## 三、修复项设计

### 修复 0：压缩阈值动态挂钩模型上下文窗口（AutoCompactingChatMemory + AssistantRegistry）

现状：`agent.memory.compact-threshold-tokens` 全局写死 24000（`AssistantRegistry.java:176`），与模型能力脱钩；`ModelProfile.contextWindow` 早已存在但仅展示用。事故实证：GLM-5.3（128K+ 窗口）在 85K 输入下全程正常工作，24K 阈值既拦不住又触发死循环——若阈值挂钩窗口（128K×0.6≈76K），事故窗口 63K 根本不会触发压缩，事故不发生。

- 阈值改为**压缩时动态计算**：`effectiveThreshold = profile.contextWindow × COMPACT_CONTEXT_RATIO(0.6)`；档案未配 contextWindow 时回退构造参数（现 env `agent.memory.compact-threshold-tokens`，默认 24000）。
- 0.6 的比例留足输出 token + 工具 schema + system + 估算误差余量；估算器按 4 字符/token 对中文偏乐观（中文实际 ~1.5 字符/token），比例必须保守。
- 构造参数语义改为「兜底默认」，现有测试传阈值行为不变；新增单测验证 contextWindow 生效与回退。

### 修复 1：指数退避 + 摘要区收敛（AutoCompactingChatMemory）

实施中修正了机制认知（比初版诊断更进一步）：死循环的真正驱动不是「保留区超阈值后压缩必败」，而是
**摘要区富内容上的反复失败重试**——压缩 #7 成功后旧区只剩 356 tok 摘要（< 500 防抖线，本会自然止住），
但 13:59/14:02 的超时是切回 43 条富消息的旧区上的失败重试（固定 60s 退避 × GLM 同步 120s 必超时，
直到 turn 被框架计数掐断）。据此：

- **指数退避**：`noCompactBeforeAt = now + min(60s << consecutiveFailures, 30min)`；成功归零。
  富区持续失败时尝试间隔 60s→120s→240s→…，14 分钟回合内空烧从 6+ 次降到 ~4 次。
- **摘要区收敛链**：流式摘要（修复 3）让富区一次压成 → 旧区只剩历史摘要 → 500 tok 防抖 +
  「仅旧摘要跳过」（5s 小冷却，不计失败）双闸收口 → 无 LLM 空转，自然收敛。
- 原计划的「结构性躺平（保留区≥阈值跳过）」经推演**取消**：它会误伤 200K→80K 这类有效收缩；
  上述三招已覆盖死循环场景。
- 冷却字段 `noCompactBeforeAt` 包级可见，供单测模拟冷却过期并断言指数间隔。
- 有效阈值解析走 DB 指针（`defaultProfile`），加 5s TTL 缓存避免每条 add 查库。

### 修复 2：仅旧摘要的摘要区跳过（AutoCompactingChatMemory）

- `doCompact` 组装 `oldMessages` 后检测：全部消息都是 `AiMessage` 且文本以 `SUMMARY_HEAD` 开头 → 空转 5s 冷却（`SKIP_COOLDOWN_MS`，不计失败、不打模型）后返回，debug 日志限频。
- 与修复 3 叠加效果：压缩成功后残留的「只剩摘要」旧区被防抖+跳过双闸收口，不再有任何 LLM 空转。

### 修复 3：摘要调用改流式（AutoCompactingChatMemory + AssistantRegistry）

- `ModelProfileRef` 增加 `streamingModelBuilder`（`Function<ModelProfile, StreamingChatModel>`），AssistantRegistry 构造处传 `modelFactory::streamingChatModelOf`（现成，含 SelfHealingStreamingChatModel 包装）。
- `summarizeChunk` 优先走流式：调用线程直接发起 `chat(prompt, handler)`，`onCompleteResponse` 补全 CompletableFuture（取 `aiMessage().text()`），`onError` 异常补全；超时仍是 `future.get(remaining)`。`streamingModelBuilder` 为 null 时回退现有同步路径（测试/兜底兼容）。
- 流式发起不占 SUMMARY_EXECUTOR 线程（HTTP 客户端自身异步）；同步回退路径保留线程池防并发失控。

### 修复 4：幽灵流全量保活（StreamFinale + HiMateService）

现状 detach 清单（`HiMateService.chatStream` 的 detachTask）一次摘掉 hub/tracker/监听/通知器/供给器，幽灵流变「全盲」。改为两段清理语义：

- `StreamFinale` 拆双任务：`abort()` 跑轻量 abortTask（不再摘任何东西，仅登记看门狗——hub 对死订阅者本就在 send 失败时自清理）；`finish()` 跑完整 detachTask + release。abort 先发生时，自然收尾仍会执行完整 detachTask（各自幂等标记）。
- HiMateService 清理项重新分配：
  - **仅 finish（真正结束）**：streamHubs.remove + hub.completeAll + roundTracker.remove + unbindEffort + clearInterjections + setCompactionListener(null) + setCurrentTaskSupplier(null) + setFile/ShellConfirmNotifier(null)
  - **abort（幽灵期）保留**：roundTracker（bump 继续计数 + `turnStore.updateRounds` 继续落库）、压缩监听（重连观看者能看到压缩进度）、任务供给器（幽灵期压缩摘要仍带进行中任务）、文件/Shell 确认通知器（幽灵期弹确认仍可达 UI）、hub 本体（joinStream 重连继续看实时事件，不再秒收 done）
- 效果：幽灵流全程预算表真实、观看窗口实时、收尾（自然完成/onError/看门狗）统一走 release 清理，无泄漏。
- `StreamFinaleTest` 随 API 调整更新。

## 四、测试与验收

- 新增/修改单测：
  - `AutoCompactingChatMemoryTest`：结构性躺平不打模型；仅旧摘要跳过；指数退避冷却断言；流式摘要模型驱动压缩成功；回归既有 12 个用例全绿。
  - `StreamFinaleTest`：abort 轻量、finish 全量、先 abort 后 finish 仍全量清理、release 单次生效。
- 命令（AGENTS.md 约定，必须带 tmpdir）：

      cd backend && mvn test -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target

- push 前编译 + 全量单测通过；桌面版安装实测不在本次范围（纯后端行为修复，无打包面改动）。

## 五、提交拆分（中文 conventional，按主题）

1. `docs(plans): 记忆压缩死循环与幽灵流失明修复计划`
2. `fix(memory): 治压缩死循环——阈值挂钩模型窗口、摘要流式、防抖修正与指数退避`（修复 0+1+2+3；同文件同主题强耦合，合并一个提交）
3. `fix(agent): SSE 超时幽灵流保活——轮次追踪与观看窗口不再失明`（修复 4）

实施中追加发现（随提交 2 落地）：
- 既有「摘要区过小」防抖公式反转 bug：`estBefore - estimateTokens(摘要区)` 算的是保留区体量，
  变量名叫摘要区——防抖从未生效，超阈值窗口每次 add 都重打一次摘要。已修正为摘要区自身体量。
- 增量防抖（距上次摘要新增 <500 tok 跳过）+ 成功压缩 60s 冷却（每会话至多每分钟压缩一次）。

注意：工作区有他人进行中改动（ARCHITECTURE.md、backend/pom.xml、frontend/src/scenes/scenes.css），**不得**混入本主题提交。

## 六、风险与回滚

- 修复 1：保留区 ≥ 阈值期间窗口维持大输入（本轮照旧），跨回合锚点自愈后恢复压缩——可接受的中间态，治本（占位裁剪）已列为后续项。
- 修复 3：流式摘要依赖档案 `streaming=1`；个别兼容网关关流式时 `streamingModelBuilder` 仍会构建流式客户端——回退路径按 `profile.streamingEnabled()` 判空兜底同步。
- 修复 4：hub 幽灵期存活意味着 buffer 继续积累（分钟级幽灵流可接受）；看门狗 30min 强制释放路径不变，泄漏风险不升。
- 全部改动集中于 `AutoCompactingChatMemory` / `StreamFinale` / `HiMateService` / `AssistantRegistry`（一行 wiring），出问题按 commit 粒度回滚即可。
