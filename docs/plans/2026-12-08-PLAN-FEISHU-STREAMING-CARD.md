# PLAN：飞书流式卡片（AI 回复逐字上卡，对齐 Pi/picoclaw 成熟模式）

> 2026-12-08 规划。参考实现 `D:/code/picoclaw` 的 `pkg/channels/feishu/feishu_stream*.go`（CardKit 实体卡 + 元素级流式 + 自适应节流 + 封卡降级），并整体吸收其《2026-10-04-feishu-streaming-card-bug-review》（B1 超长卡永不封板 / B2 抢卡幽灵卡 / O1-O3 节流优化）的教训与不变量。
> 与既有文档的关系：`PLAN-CHANNEL-GATEWAY.md` §三「流式输出 → 一期只发收尾全文」的限制由本文推翻升级；`PLAN-FEISHU-UPGRADE.md` 十项已全部落地，本文在其出站面之上演进。
> 前置侦察（已完成）：Java SDK 2.5.3 `cardkit().v1().card()` 的 create/update/settings 与 `cardElement().content()` 已用 javap 验证存在且形状明确；`Client.Builder` 不支持 baseUrl 注入（单测策略据此定为纯函数测试）。

## 一、目标与现状差

- **现状**：飞书用户发消息 → `ChannelInboundDispatcher.dispatch()` 调 `HiMateService.chat()`（同步阻塞到终态）→ 收尾 `sendReply` 一次性发全文。生成 3 分钟 = 用户在飞书干等 3 分钟零反馈（只有 Typing 表情）。
- **目标**：回复开始生成时立刻发一张「打字机」流式卡片——正文逐字出现、思考/工具过程进可折叠面板、危险命令确认卡有提示行、停止/出错有终态收口；本地 UI 与飞书同源同权（同一 TokenStream 的两个订阅面）。
- **不改变**：入站链路（WS/白名单/绑定/补投递/命令）零改动；`Channel` 接口零改动；同步全文路径保留为降级开关（配置关闭流式时完全回退现状）。

## 二、picoclaw 模式提炼与取舍（逐条映射）

| picoclaw 模式 | HiMate 采纳方式 |
|---|---|
| 两步开卡：CardKit `card.create`（schema 2.0 实体）→ `im.message.create` 发 `{"type":"card","data":{"card_id":...}}` | 同法。实体卡按 card_id 整卡更新，比 im message patch 可靠（picoclaw 实证） |
| 正文流式走 `cardElement.content` API（`PUT .../elements/answer_content/content`），**每次全量写** + `sequence` 严格递增；打字机效果是飞书原生 `streaming_config`（print_frequency_ms=70） | 同法。seq 用 per-streamer 小整数从 0 递增（picoclaw 教训：UnixMilli 超 int32 → 9499） |
| 自适应节流：answer 写遇 200ms，>24KB → 500ms，>48KB → 1s（元素 API 每次带全量文本，成本 O(answer)）；compose/sanitize 只在真正写遇时算（O(n²) 教训 O1/O2） | 同法，常量照搬 |
| 过程面板：collapsible_panel（element_id `agent_process_panel`），推理轮 + 工具步骤时间线混排，头部统计「N 轮推理 · M 次工具 · 耗时」；面板刷新走全卡 `card.update`（800ms 节流，phase 变化强制穿透） | 简化版：v1 面板 = 思考当前轮（截 2000 字符）+ 工具步骤行（⏳/✓ + 耗时）+ 轮数统计 + 确认提示行；不做 picoclaw 的 reasoning 多轮归档时间线（HiMate 思考流 v1 只显示当前轮，完成轮压一行「第 N 轮 · 工具 M 次」）——面板预算压力与实现复杂度都低一档 |
| 状态行 phase：loading→thinking→answer，div+icon+plain_text（元素 API 写不了 div，phase 只能经全卡刷新送达——300313 教训） | 同法，三 phase 原样保留 |
| 封卡：final card（panel 折叠 + 全文 + footer + `streaming_mode:false`）→ `card.settings`（settings 是 **JSON 字符串**）关闭流式 + 设 summary（首行截 120） | 同法。footer v1 显示模型/轮数/工具数/耗时（token 用量 v1 不做） |
| 超长防护：封卡 answer clamp 24KB + rune 安全截断 + 尾注「内容过长已截断」，余量按 4000 字分段补发；封卡被拒降级 minimal 卡（无面板 12KB 硬预算）（B1 教训：30KB 超限 → 卡永不封板 + 用户零反馈） | 同法全盘移植，余量补发复用既有 `chunkText`/`sendText` |
| 200850（飞书超时关流）：settings reopen（`streaming_mode:true`）→ 重试一次 → 仍败 `streamingLost` 降级（answer 改由全卡刷新承载，config 换 `update_multi`）；**卡片失败绝不失败 LLM 回合** | 同法全盘移植 |
| 300309（已封）吞掉；300305（>200 元素）→ 条目上限 20 + 早期折叠提示行；图片 `![alt](url)` 只放行 `img_v2_/img_v3_` key，其余降级链接（200570 教训） | 同法（v1 工具行一条一元素，20 条远低于 200，enforce 用条目数上限实现） |
| send queue：单飞 pump，网络调用在 streamer 锁外、按 seq 串行（锁内持网络调用会拖死 token 回调） | 同语义，Java 用 **per-streamer 单线程虚拟线程 executor**：回调线程只 `synchronized` 更新状态+submit，发送全在 executor 串行 |
| 空卡取消：从未显示任何内容的卡（纯 spinner）→ 删消息（`im.message.delete`）而非封「已中断」卡（中断卡刷屏事故教训） | 同法 |
| 幽灵流/身份：streamer 绑定 sessionKey，TTL 复用矩阵、CAS 删条目、陈旧卡 superseded 封板（B2 教训） | **结构性免役**：HiMate 每回合新建 streamer、无跨迭代复用（dispatcher 每条消息一个生命周期），B2 三变体不存在；streamer 生命周期严格挂在会话锁的获取-释放区间（锁被谁持有 streamer 就属于谁） |
| 卡片按钮（stop/审批）走 `card.action.trigger` 回调 | **v1 不做**：Java SDK 2.5.3 的 `EventDispatcher` 无卡片动作 handler（javap 验证）；「停止」用既有文本命令（已落地且能打断） |

不采纳/缓做（记录理由）：
- spinner GIF 上传（custom_icon）：纯装饰，标准 icon 足够，省一条上传链路与失败面。
- 面板 narration 旁白轨（灰字 5 行）：HiMate 的 token 流多轮旁白进正文（`ensureParagraphBreak` 分段），v1 旁白直接作为正文一部分流式显示，不单列灰字轨——视觉略糙但语义一致，观察后觉得乱再补。
- 多段卡（splitMarkerStreamer）：HiMate 无此概念。

> **落地修订（2026-12-08 二次迭代）**：「token 用量 footer」按用户反馈提前落地——`usage` 载荷补 `reasoningEffort`（AssistantRegistry.effortOf 新读取口），新增 `onUsage` 观察者钩子，封卡 footer 呈现 模型 · 强度 · ↑↓token（缓存）· 上下文（万位格式化），缺项优雅省略；done 后迟到用量幂等丢弃。

> **落地修订（2026-12-08 三次迭代，样式对齐 picoclaw）**：过程面板从「单行 markdown 流」重构为 **picoclaw 同款结构化时间线**——推理轮按工具边界/终态归档（✓ 绿 + 耗时 / ▸ 橙进行中 + 缩进正文 2000 rune 换行保留），工具步骤带参数预览与**结果内容**（短结果并入参数行 `args → result`，长结果「结果/错误」标签 + 逐行 inline code ≤6 行/600 字），失败前缀启发式（执行失败/【工具调用失败】）标红 ✕，等待模型行（工具反馈已回喂 → 下一思考/正文 token 清除），条数上限 12+12 + 折叠提示，文本预算梯降 16K→8K→3K→1K→0（超 30KB 全卡硬限逐级收缩）；封卡 footer 美化（绿色 ✓ 已完成 + 灰色细节段，单轮无工具不再显示「1 轮 · 0 次工具」噪音，多步任务亮 ⟳/🔧 徽记）；**无过程内容的纯问答封卡不渲染面板**（答案 + footer 即整卡）。§二/§八中与 v1 简化面板、footer 形态相关的描述以本修订为准。

## 三、总体设计

### 3.1 链路图

```
飞书用户消息（WS，既有链路不动）
  → ChannelInboundDispatcher.dispatch()
      ├─ 配置 streaming=false 或创建卡片失败 → 既有同步路径（chat + sendReply，现状行为）
      └─ streaming=true → new FeishuCardStreamer(...)（内部先建卡，失败自动降级同步路径）
            → HiMateService.chatStreamObserved(request, streamer)
                ├─ busy（会话锁占用）→ streamer.onFinal("", SESSION_BUSY) → 回「忙」文案（对齐 PLAN-CHANNEL-GATEWAY §二忙态口径）
                ├─ 同步完成分支（媒体/模型不支持流式/解析失败）→ onFinal(文本) → 封卡
                └─ 流式接管 → streamToken 各回调点显式通知 observer：
                      onPartialResponse → obs.onToken
                      onPartialThinking → obs.onThinking
                      beforeToolExecution → obs.onToolCall
                      onToolExecuted → obs.onToolResult
                      onCompleteResponse/onError → obs.onFinal
                  cancelStream（真停止，含飞书「停止」命令与本地 UI 停止）→ obs.onFinal(USER_STOPPED)
            → streamer：节流后经单线程 executor 调 CardKit API（answer 元素写 + 全卡刷新 + 封卡 + settings）
            → onFinal 时回调 onDone → dispatcher 推进游标 + 删 Typing 表情
```

### 3.2 observer 接口（`service/StreamCardObserver.java`，接口在 service 包——依赖方向 channel→service 不成环）

```java
public interface StreamCardObserver {
    void onToken(String token);          // 正文增量（onPartialResponse 同点）
    void onThinking(String text);        // 思考流增量（onPartialThinking 同点，累积语义）
    void onBeforeTool();                 // 工具边界（beforeToolExecution 同点）——复刻 hub.ensureParagraphBreak 判定补 "\n\n"，正文与卡片视觉一致
    void onToolCall(String id, String name, String args, int round);            // 工具开始（beforeToolExecution 同点）
    void onToolResult(String id, String name, String output, Long durationMs);  // 工具结束（onToolExecuted 同点）
    void onRound(int round);             // agent 轮次推进（roundTracker 回调同点）
    void onConfirmRequired(String confirmId, String description, String kind);  // 确认卡提示（面板提示行，v1 不做远端批准）
    void onFinal(String fullText, String errorCode, String errorMessage);
    // fullText=null 表示用 observer 自身 onToken 累积值；errorCode=null 正常完成；
    // USER_STOPPED/SESSION_BUSY/BUDGET_EXHAUSTED/UPSTREAM_TRANSIENT/UPSTREAM_PARAM_ERROR/UPSTREAM_FAIL/INTERNAL
    // 由 observer 内部映射为终态文案（预算耗尽/瞬态失败提示「发『继续』接着做」）
}
```

- **不解析 SseEventBuilder**（其内部 StringBuilder 私有无读口，已 javap 确认）——事件在产生点显式通知，类型安全。
- **roundStat/progress/usage 事件 v1 不通知**：手机卡片信息密度优先正文与工具；media 结果的 fileUrl 拼进收尾文本（markdown 链接，注明本机地址外网不可达的限制；飞书图片消息直发留二期）。
- **onFinal 全局恰好一次**：`notifyObserverFinal` 帮助方法取 observer → onFinal → 从注册表摘除；streamer 自身 done 标志双守卫（并发 cancelStream/onError 竞态无害，先到者封卡）。
- **onFinal 永不阻塞调用线程**（评审 P0-1 修订）：封卡等全部网络动作走 streamer 单线程 executor；onDone（游标推进）在封卡任务完成后由 executor 调用，不在 onFinal 返回处同步执行。
- `chatStreamObserved` 返回 void：**所有路径保证恰好一次 onFinal**（终态核对清单见 §3.3.1），dispatcher 不区分不等待。

### 3.3 HiMateService 改动点（全部一行级）

| # | 位置 | 改动 |
|---|---|---|
| 1 | 新成员 | `streamObservers: ConcurrentHashMap<String, StreamCardObserver>`（与会话锁同生命周期：注册于 chatStreamObserved，摘除于 notifyObserverFinal） |
| 2 | 新方法 | `chatStreamObserved(request, observer)`：ensureSession → 注册 → `chatStream(request, new DiscardingSseEmitter())` → catch 兜底 onFinal(INTERNAL) |
| 3 | 新方法 | `notifyObserverFinal(sessionId, fullText, code, msg)` 统一出口：取 observer → onFinal → 摘除（幂等；observer 自身 done 标志双保险） |
| 4 | chatStream busy 分支（**两处子分支都要**） | tryLock 失败后：join 成功子分支与 join 失败子分支**都** `notifyObserverFinal(sessionId, null, "SESSION_BUSY", "该会话正在处理上一个请求…")`——join 成功=本地流占锁，渠道消息按忙处理而非静默观看 |
| 5 | doChatStream 同步分支 ×6 | media 只读降级/media 完成（fileUrl 拼链接）/media stopped(静默 USER_STOPPED)/IMAGE_INVALID/FILE_QA 解析失败/streamSyncFallback（逐段 onToken + onFinal）——各 1-2 行 |
| 6 | doChatStream 兜底 catch | `notifyObserverFinal(sessionId, null, "UPSTREAM_FAIL", msg)`（评审 P0-2） |
| 7 | streamToken ×7 | onPartialResponse/onPartialThinking/beforeToolExecution（onBeforeTool+onToolCall）/onToolExecuted/onCompleteResponse/onError/onStart 失败 catch——各一行 observer 通知；onError 的 code 映射复用既有 userStopped/budgetExhausted/transientFailure 判定 |
| 8 | cancelStream | hub 摘除插话之后 `notifyObserverFinal(sessionId, null, "USER_STOPPED", null)`（尾流 token 到达时 observer 已 done，幂等忽略；abortStream 幽灵流路径**不动** observer——幽灵期卡片继续更新到自然收尾，对齐 hub 保活语义） |
| 9 | roundTracker 回调 / 确认卡 lambda | round 事件与 confirm_required 各加一行（createHub 两 lambda + replayPendingConfirms + roundTracker） |
| 10 | resumeInterruptedTurn 两处校验失败 | 防御性 onFinal（渠道侧 resumeTurnId 恒 null，正常不可达；评审 P0-2） |
| 11 | 新内部类 | `DiscardingSseEmitter extends SseEmitter`：覆写 `send(Object)`、`send(Object, MediaType)`、`send(SseEventBuilder)`、`complete()`、`completeWithError(Throwable)` 全部空实现（Spring 6.2.1 的 `send(Set<DataWithMediaType>)` 是包私有不可覆写，但 hub 广播与 SseEvent 全走 public `send(SseEventBuilder)`，覆盖完整；绕过 earlySendAttempts 缓存，零内存驻留——评审 P1-1） |

- `joinStream`（多窗口观看）不动：飞书 observer 不是 SSE 订阅者，与 hub 互不干扰。
- 本地 UI 完全无感：observer 注册表非空才走通知，本地窗口照常。

### 3.3.1 终态核对清单（批次 A 验收项——每条 return 路径必须有 onFinal 或注明不可达）

| 终态路径 | 通知 |
|---|---|
| chatStream busy：join 成功 / join 失败 | SESSION_BUSY（同步，dispatch 线程） |
| doChatStream：media 只读降级 / media 完成 / media 停止 / IMAGE_INVALID / FILE_QA 解析失败 / streamSyncFallback / 兜底 catch | 各自文案（同步） |
| resumeInterruptedTurn 校验失败 ×2 | 错误文案（防御性，渠道不可达） |
| streamToken onCompleteResponse | 正常完成（异步，回调线程） |
| streamToken onError（userStopped/budget/transient/param/generic） | 映射 code（异步） |
| streamToken start() 失败 catch | INTERNAL（异步） |
| cancelStream | USER_STOPPED（调用线程，封卡异步） |
| 幽灵流 abortStream / 看门狗 | 不挂——仅本地 SSE 路径存在，渠道回合无 SSE 超时；cancelStream 时卡片已封，宽限看门狗 onFinal 幂等空转（已核 StreamFinale） |

### 3.4 FeishuCardStreamer（`channel/FeishuCardStreamer.java`，新类）

```java
class FeishuCardStreamer implements StreamCardObserver {
    // 不可变
    private final String chatId, triggerMsgId;   // 触发消息（卡片回复引用它）
    private final FeishuChannel channel;         // 复用 api() 客户端与 jsonEscape/chunkText
    private final Runnable onDone;               // 游标推进 + 删 Typing（dispatcher 注入，onFinal 后执行一次）
    private final ExecutorService sendExecutor;  // per-streamer 单线程虚拟线程池：全部 CardKit 调用在此串行
    // 可变（synchronized(this) 保护；JSON 构建在锁内、网络发送在 executor）
    private String cardId;                       // CardKit 实体 id（创建成功后）
    private boolean created, done, streamingLost;
    private final StringBuilder fullText;        // 全文累积（与 hub.replayBuffer 同源）
    private final StringBuilder curThinking;     // 当前思考轮
    private final List<String> toolLines;        // 工具时间线行（含 running ⏳）
    private int rounds, seq;                     // seq：CardKit 序列号，从 0 严格递增
    private String phase;                        // "" | thinking | answer
    private long lastAnswerAt, lastPanelAt, startAt;
    private String confirmNote;                  // 待确认提示行（onToolResult 覆盖清空）
}
```

生命周期与语义：

1. **创建（构造即建卡）**：`card.create`（type=card_json，data=初始卡 JSON）→ 拿 cardId → `message.create`（msgType=interactive，content=`{"type":"card","data":{"card_id":...}}`，引用回复 triggerMsgId 走既有 reply 接口降级普通发送）→ 拿 msgId → **建卡成功即删 Typing 表情（卡片取代之，评审 P1-3）**。**任何一步失败：created=false**（工厂方法返回 null），dispatcher 走同步路径，`channel` 记 warn 提示检查 cardkit 权限。
2. **onToken**：done 守卫 → fullText.append → phase=answer → 节流判定（`200ms / >24KB 500ms / >48KB 1s`，phase 变化强制穿透）→ 过窗则锁内构建 content（v1 无灰字轨，content=fullText 全文快照 + 图片 sanitize）→ submit 到 executor → `cardElement.content`（全量+seq++）。失败处理：200850 → settings reopen（`{"config":{"streaming_mode":true}}` + seq）→ 重试一次 → 仍败 `streamingLost=true`（后续 answer 改由全卡刷新承载，config 换 `{"update_multi":true,"width_mode":"fill"}`）；其余失败仅 log warn（下次写遇自愈，全量语义）。
3. **onBeforeTool / onThinking / onToolCall / onToolResult / onRound / onConfirmRequired**：done 守卫 → 更新面板状态（onBeforeTool 条件补 `\n\n` 复刻 hub 判定；thinking 追加；running 行 / 完成行 + 耗时；轮数；确认提示行；onToolResult 覆盖清空确认行）→ 面板节流（800ms，phase 变化强制）→ submit → `card.update` 全卡（answer 快照 clamp 12KB 纯显示层——评审 P1-5；**必须带 streaming_config**，否则打字机静默死亡，picoclaw 实证）。面板失败永不致命（`logPanelErr` 口径：只 warn 不影响 answer）。
4. **onFinal**：done 双检 → done=true → fold 当前 thinking 轮 → submit 封卡任务到 executor（**onFinal 本身立即返回，绝不在调用线程做网络**——评审 P0-1；单线程 executor FIFO 保证封卡排在所有在途更新之后）。封卡任务：构建 final 卡（panel 折叠 + answer=clamp24KB(全文) + footer + config streaming_mode=false）→ `card.update` 封卡：成功 → 余量 `chunkText(4000)` 逐段 `sendText` 补发（best-effort，失败 log）；失败 → minimal 卡（无面板 + 12KB 硬预算）重试一次；再失败 → log error + **sendText 全文兜底**（HiMate 加一条 picoclaw 没有的终极兜底：封卡彻底失败时至少全文送达，B1 的「零反馈」绝不允许）→ `card.settings`（settings=**JSON 字符串** `{config:{streaming_mode:false, summary:{content:首行截120}}}`）→ **空卡判定**（fullText 空且面板空且无 thinking 且无确认行）：`message.delete` 撤回卡片消息代替封卡，且按 errorCode 发兜底文本（SESSION_BUSY → 忙文案；USER_STOPPED → 静默不回，「停止」命令已有独立回执；其余错误 → 错误文案）——评审 P0-3 → onDone.run()（游标推进，executor 线程内）→ executor shutdown。
   - errorCode 语义映射：USER_STOPPED → 状态行「⚠ 已停止（可发『继续』接着做）」；BUDGET_EXHAUSTED/UPSTREAM_TRANSIENT → 「⚠ 轮次预算用完/模型暂时无响应，进度已保留，发『继续』接着做」；SESSION_BUSY 文案即忙提示；其余 → 「⚠ 出错：msg 截 200」。
   - **封卡顺序**（对齐 picoclaw B1 修复）：封卡（card.update）在前、closeStreaming（settings）在后、余量补发在封卡成功后——settings 失败不回滚封卡（卡片已是终态，只是 summary 未更新，可接受）。
5. **节流与 executor 细节**：回调线程（TokenStream 回调/dispatch 线程/cancelStream 调用线程）在 `synchronized(this)` 内只做状态更新+JSON 构建+submit，绝不发网络；executor 单线程串行保证 seq 到达序（低 seq 后到会被飞书拒 9499，丢帧自愈但不允许封卡被拒）。per-streamer executor 用 `Executors.newSingleThreadExecutor(Thread.ofVirtual().name("feishu-card-", n).factory())`，封卡任务尾部 shutdown（已提交任务跑完）。
6. **onDone 异常兜底**：executor 若已 shutdown 导致 submit 被拒（理论不应发生），catch 后在调用线程同步执行 onDone（游标推进幂等）。

### 3.5 卡片 JSON 结构（Jackson Map 构建，禁手拼——复杂数据结构手拼必炸）

初始卡 / 刷新卡 / 封卡的骨架全部照搬 picoclaw（schema 2.0），v1 元素集：

```
初始卡：config(streaming) + body[
  collapsible_panel(agent_process_panel, expanded=true, header="🧠 Agent 过程 · 0 轮", border grey, [markdown " "]),
  markdown(answer_content, content="", text_size normal_v2),
  div(loading_icon, icon=time_outlined 14px, text=plain_text 正在加载上下文… notation grey)
]
刷新卡：config(streaming，**流式期每张全卡必带**) + body[
  panel(expanded=true, header=统计行, [thinking 缩进块 / 工具行 ⏳✓ / 确认提示行 / 折叠提示]),
  markdown(answer_content, answer 快照 clamp 12KB——评审 P1-5),
  div(loading_icon, phase 文案：🧠 正在思考… / ✍ 正在生成回答… / 正在加载上下文…)
]
封卡：config(streaming_mode=false) + body[
  panel(expanded=false, header=统计行, [...]),
  markdown(answer_content, clamp24KB 全文 + 尾注),
  markdown(footer: 模型 · N 轮 · M 次工具 · 耗时 —— grey notation)
]
minimal 封卡：config(streaming_mode=false) + body[markdown(answer_content, clamp12KB), markdown(footer)]
降级刷新卡（streamingLost）：config 换 {"update_multi":true,"width_mode":"fill"}，其余同刷新卡
```

- 工具行格式：运行中 `⏳ \`name\` args截80`；完成 `✓ \`name\` (1.2s)`（name 内反引号替换 `'`，对齐 picoclaw feishuMonoToolName）；多行 args 压成单行（空白折叠）。**不展示工具输出内容**（v1 简化：无输出预算压力，面板元素数恒定可控）。
- thinking 缩进块：`lark_md` 前缀两空格 + 截 2000 字符 + 尾注。
- 确认提示行：`⚠ 等待确认：description截80（请在 HiMate 本地窗口批准）`——v1 不做远端批准（SDK 无 card action 回调），文案明示去本地批准。
- 元素上限保护：工具行/思考块合计 >20 条时丢最旧并插「⚡ 已折叠：N 项早期过程」提示行。

### 3.6 可测性缝（评审 P1-2）

CardKit 调用收敛到包可见接口 `FeishuCardApi`（`createCard/sendCardMessage/updateCard/elementContent/cardSettings/deleteMessage`，返回统一 `ApiResult(ok, code, msg)`），FeishuChannel 提供 SDK 实现（复用 api() 客户端与 99991400 退避），FeishuCardStreamer 只依赖接口——单测注入 fake 断言完整调用序列（创建→元素写×N→封卡→settings），无需 HTTP stub（SDK Builder 无 baseUrl 注入，已验证）。

### 3.7 防护矩阵（picoclaw bug 评审教训全吸收）

| 故障 | 防护 |
|---|---|
| 封卡 JSON >30KB（B1） | answer clamp 24KB + rune 安全截断 + 尾注；余量分段补发；minimal 卡兜底；sendText 终极兜底 |
| 面板刷新携带超长 answer 快照 | 刷新卡 answer 快照同样 clamp（24KB）；全卡 JSON 本地预检 29.5KB（panel 文本预算梯降 16000→8000→3000→1000→0） |
| 全卡更新丢 streaming_config → 打字机死亡 | 刷新卡 builder 强制携带 streaming config（同一函数产出，不可能漏） |
| 200850 长静默关流 | reopen→retry→streamingLost 降级链；面板刷新兼作 keep-alive |
| seq 溢出/乱序 | per-streamer 从 0 递增 int；单线程 executor 保序 |
| 空中断卡刷屏 | 空卡（无内容无面板）取消走 message.delete |
| 图片 url 非法 key（200570） | `![alt](x)` 仅放行 img_v2_/img_v3_，其余降级 `[alt](x)`（含一层括号配平正则，B5 教训） |
| 卡片 API 失败炸 LLM 回合 | **铁律：卡片失败绝不失败回合**——所有发送异常 log 后吞，onFinal 永不抛 |
| 创建卡片失败（权限/网络） | 降级同步路径（chat + sendReply），行为=现状；warn 日志提示检查 cardkit 权限 |
| 中文截断乱码 | rune 安全截断（cutOnRuneBoundary 同款，不劈代理对） |

## 四、配置

- `FeishuSettings.Config` record 加 `boolean streaming` 字段；**反序列化缺省歧义用 `Boolean streaming` 承接（null=true）**，normalize 转 boolean——旧 feishu.json 无此字段时默认开启，不回退现状（用户装了就是要用）。`normalize` 同步补默认。
- 无独立节流配置（常量写死，对齐 picoclaw）；后续有真实需求再加。
- 前端设置页 v1 不加开关（后端字段先行，UI 随联调批次补）。

## 五、权限与部署

README 渠道段新增权限清单（自建应用后台勾选）：
- `cardkit:card`（查看、评论、编辑和管理卡片——卡片实体增删改查；缺它建卡 99991672，自动降级同步路径）
- `im:message:send_by_chat`（已有）、`im:message:delete`（撤回机器人消息——空卡删除用；缺失时空卡删除降级为封「已取消」卡，不炸）
- 频控：CardKit 更新接口与消息接口同样受 99991400 限频，节流间隔（200ms/800ms）即为此设计，退避重试复用既有逻辑。

## 六、批次与验收

| 批次 | 内容 | 涉及文件 | 验收 |
|---|---|---|---|
| A | observer 接口 + HiMateService 挂点（§3.3 全表 + §3.3.1 终态核对清单）+ DiscardingSseEmitter + streamObservers 注册表 | StreamCardObserver(新)、HiMateService、DiscardingSseEmitter(新) | compile + 全量单测回归（observer 未注册时零行为变化）；DiscardingSseEmitter 单测（send/complete 吞且不抛）；§3.3.1 清单逐条走查通过 |
| B | FeishuCardApi 接口 + SDK 实现 + FeishuCardStreamer 骨架：两步开卡 + onToken 全量流式 + 自适应节流 + seq + 200850 降级链 | FeishuCardApi(新)、FeishuChannel（实现）、FeishuCardStreamer(新) | fake Api 单测：开卡失败返回 null、元素写全量+seq 递增、节流判定（纯函数）、200850→reopen→retry→degrade 序列 |
| C | 面板与收尾：thinking/工具行/轮次/确认提示 + onFinal 封卡全链（minimal 兜底/sendText 终极兜底/余量补发/空卡删除+兜底文案/settings 摘要）+ onDone | FeishuCardStreamer | fake Api 单测：封卡必达三兜底路径、空卡判定+兜底文案映射、余量切分、final/minimal 卡 JSON 快照断言 |
| D | dispatcher 接线 + 配置开关 + 降级同步路径 + SCENE_PREAMBLE 更新 + README 权限段 | ChannelInboundDispatcher、FeishuSettings、SCENE_PREAMBLE、README | 单测：配置归一化（旧 JSON 缺字段=true）、streaming=false 走同步路径、建卡失败降级同步、onDone 游标推进；真实收发联调清单（下） |

- 每批独立 commit（中文 conventional，scope=channel）；批次 A/B/C 靠既有全量单测回归 + 新增单测；真机联调（WS/REST/卡片渲染）单列：
  - [ ] 发消息 → 秒出卡片，正文打字机逐字，结束后 summary 收口
  - [ ] 带 工具调用 的任务：面板轮次/工具/耗时正确，正文旁白分段连续
  - [ ] 「停止」：卡片立即收口「已停止」，本地 UI 同步无异常；尾流不上卡
  - [ ] 预算耗尽/瞬态失败：状态行提示「发『继续』接着做」，实际可继续
  - [ ] 超长回复（>24KB）：卡片截断+尾注，余量分段补发无丢失
  - [ ] 危险命令：确认提示行出现，本地批准后工具继续
  - [ ] 挂起 >10 分钟（200850 场景）：reopen 或降级，卡片不死
  - [ ] 关闭 streaming 配置：行为完全回退现状（全文回复）
  - [ ] 无 cardkit 权限的新应用：自动降级同步路径 + 明确 warn
- 红线：push 前 `mvn -q compile` + 全量单测（`mvn test -DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target`）。

## 七、风险

- **SDK Builder 形状**：CardKit 四个 API 已 javap 预验证；响应体字段（CreateCardRespBody.getCardId）已验证。残余风险在 Settings/Update 的实际行为（如 settings 必须是 JSON 字符串的口径以真机为准），落地时以编译+联调为准，不臆造。
- **token 流与卡片更新的性能**：onToken 每 token 一次锁+节流判定（O(1)）+偶发全量构建（O(全文)但 200ms 一次）——比 picoclaw 的 O(n²) 教训（O1）更优，锁竞争极低（回调线程单生产者）。
- **executor 泄漏**：onFinal 保证 shutdown；streamer 若因极端 bug 未收 onFinal，executor 线程是虚拟线程（廉价），且 done 卡片后续事件全被守卫丢弃——可接受。
- **卡片实体配额**：每回合一张 CardKit 实体，飞书无公开配额限制，picoclaw 同模式长期运行无异常。
- **群聊**：现有白名单 p2p only，流式卡片同口径，无新面。

## 八、明确不做（v1）

卡片按钮（停止/审批远端操作——SDK 无 card action 回调）、spinner GIF、多段卡、群聊 @、reasoning 多轮归档时间线、前端设置页开关 UI。（token 用量 footer 已按用户反馈于同日二次迭代落地：usage 载荷补 reasoningEffort + onUsage 钩子 + footer 用量段，见 §二 修订注。）
