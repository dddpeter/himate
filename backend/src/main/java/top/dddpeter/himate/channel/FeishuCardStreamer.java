package top.dddpeter.himate.channel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.dddpeter.himate.service.StreamCardObserver;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 飞书流式卡片流转器（PLAN-FEISHU-STREAMING-CARD §3.4）：一个回合一张卡，实现
 * {@link StreamCardObserver}——与本地聊天窗同源消费 TokenStream 事件。
 *
 * <p>生命周期：构造即两步开卡（CardKit 实体 → interactive 消息送达，失败返回 null 由
 * dispatcher 降级同步路径）→ 流式期节流更新（answer 元素写 200ms 自适应 / 面板全卡 800ms，
 * phase 变化强制穿透）→ onFinal 封卡三兜底（final 卡 → minimal 卡 → sendText 全文）。
 *
 * <p>过程面板（picoclaw 对齐）：推理轮在工具调用边界归档、工具步骤结果上卡（含错误标红）；
 * seq 全局递增保证时间线按发生序归并；终态折叠末轮思考并回收仍在执行的工具。
 *
 * <p>线程纪律（仓库铁律）：回调线程（TokenStream 回调 / dispatch / cancelStream 调用方）只在
 * {@code synchronized(lock)} 内做状态更新 + submit，<b>绝不发网络</b>；全部 CardKit 调用在
 * per-streamer 单线程虚拟线程 executor 上严格 FIFO 执行，seq 在执行时刻分配
 * （单线程执行序==分配序，严格递增；比 picoclaw 的入队分配少一个乱序窗口）。
 *
 * <p><b>面板刷新合并</b>（2026-12-11「飞书思考/工具比 Web 慢」根因）：思考流<b>每 token</b>
 * 回调一次 onThinking，若每 token 都排一次整卡写，单线程队列被塞满 + 每次整卡 JSON 往返
 * 数百毫秒，积压越滚越大——工具/正文事件全排在几千个过期刷新后面，肉眼就是「思考慢、
 * 工具迟迟不出现」。现在改为：调用方只判定「要不要刷」（思考 800ms 节流 + 高价值事件穿透），
 * 同一时刻最多一个刷新在排队，<b>快照延到 executor 线程执行时再取</b>，排队期间的新状态
 * 自然并入，不丢最新内容也不占队列。
 *
 * <p>不变量（评审红线）：卡片失败绝不失败 LLM 回合（一切发送异常吞掉记日志，onFinal 永不抛）；
 * 封卡必达三兜底；流式期全卡必带 streaming_config；空卡取消走撤回 + 兜底文案。
 */
class FeishuCardStreamer implements StreamCardObserver {

    private static final Logger log = LoggerFactory.getLogger(FeishuCardStreamer.class);

    static final String PHASE_LOADING = "";
    static final String PHASE_THINKING = "thinking";
    static final String PHASE_ANSWER = "answer";

    /** answer 元素写遇节流（自适应：全量写成本 O(全文)，打字机由飞书原生 pacing 保平滑）。 */
    static final long ANSWER_FLUSH_MS = 200;
    static final long ANSWER_FLUSH_MS_LARGE = 500;
    static final long ANSWER_FLUSH_MS_HUGE = 1000;
    static final int ANSWER_LARGE_BYTES = 24 * 1024;
    static final int ANSWER_HUGE_BYTES = 48 * 1024;
    /** 面板全卡刷新节流。 */
    static final long PANEL_FLUSH_MS = 800;
    /** 飞书把长时间无更新的卡关掉流式模式（reopen 可救一次）。 */
    static final int STREAMING_CLOSED_CODE = 200850;
    /** 卡已封板（封卡与在途更新竞态）：吞掉。 */
    static final int ALREADY_SEALED_CODE = 300309;

    private final FeishuCardApi api;
    private final String chatId;
    private final String triggerMsgId;
    private final Runnable onDone;
    /** 面板/封卡链路（整卡写、settings、撤回）：严格 FIFO，封卡恒排在在途刷新之后。 */
    private final ExecutorService panelExecutor;
    /** 正文打字机链路（elementContent）：与面板路隔离，面板整卡往返期间打字机不停摆。 */
    private final ExecutorService answerExecutor;
    private final Object lock = new Object();
    /**
     * seq 在<b>锁内取快照时</b>分配，随任务携带——两路 executor 拆分后
     * 「执行序 == 分配序」不再成立，改由「分配序 == 内容新旧序」保证正确性：
     * 飞书按 sequence 严格递增应用更新，内容更旧的更新携带更小的 seq，乱序到达也会被服务端丢弃。
     */
    private final AtomicInteger seqCounter = new AtomicInteger();
    /** 面板刷新排队标记：全卡写只允许一个在排队（思考流每 token 都会请求刷新）。 */
    private final java.util.concurrent.atomic.AtomicBoolean panelScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    // —— 以下状态由 lock 保护 ——
    private final String cardId;
    private final String cardMsgId;
    private final StringBuilder fullText = new StringBuilder();
    /** 过程面板时间线（picoclaw 对齐）：推理轮与工具步骤按发生序归档，seq 全局递增。 */
    private final StringBuilder curThinking = new StringBuilder();
    private final List<FeishuCardJson.ReasoningRound> doneRounds = new ArrayList<>();
    private final List<FeishuCardJson.ToolStep> doneTools = new ArrayList<>();
    /** 进行中工具（id → 开始快照）：完成后移入 doneTools；运行中条目渲染在时间线尾。 */
    private final Map<String, FeishuCardJson.ToolStep> pendingTools = new LinkedHashMap<>();
    private String runningToolName;
    private String runningToolArgs;
    private long curThinkingStart;
    private boolean waitingModel;
    private String confirmNote;
    /**
     * 当前待回执的确认 id（卡片按钮 value 绑定它；回执/超时后清空，按钮随之消失）。
     * 2026-12-26 项 3：改为 FIFO 队首语义——确认项排队（上限 5），curConfirmId 恒指队首。
     */
    private String curConfirmId;
    /** 待确认队列（FIFO，上限 {@link #MAX_CONFIRM_QUEUE}）：入队时 push 尾，settle 后队首出队、下一条顶上。 */
    private final java.util.ArrayDeque<String[]> confirmQueue = new java.util.ArrayDeque<>();
    /** 确认队列上限：第 6 条起不丢单——卡面显示「另有 N 条待确认」，文本回执仍按 createdAt 取最早。 */
    private static final int MAX_CONFIRM_QUEUE = 5;
    /** 队满后被拒入队的确认条数（卡面提示用；队列消化后递减）。 */
    private int confirmOverflow;
    /** 记忆折叠进行中的面板提示（compacting 期显示，结束清空）。 */
    private String compactionNote;
    /** 插话标记行（📩 已插话：…，最多 3 条；面板提示区展示）。 */
    private final java.util.Deque<String> interjectionNotes = new java.util.concurrent.ConcurrentLinkedDeque<>();
    private int roundCount;
    private int timelineSeq;
    private int answerBytes;
    /** 回合用量（onUsage 落入，封卡 footer 展示；全部可空=上游未返回）。 */
    private String usageModel;
    private String usageEffort;
    private Long usageInputTokens;
    private Long usageOutputTokens;
    private Long usageCachedTokens;
    private Long usageContextTokens;
    /** 模型总上下文窗口（contextWindow，可空——上游未返回时不显示「/总」段）。 */
    private Long usageContextWindow;
    private long answerSentAt;
    private long panelSentAt;
    private final long startAt = System.currentTimeMillis();
    private String phase = PHASE_LOADING;
    private String renderedPhase = null;
    private boolean panelDirty;
    private boolean streamingLost;
    private boolean done;

    private FeishuCardStreamer(FeishuCardApi api, String chatId, String triggerMsgId,
                               String cardId, String cardMsgId, Runnable onDone) {
        this(api, chatId, triggerMsgId, cardId, cardMsgId, onDone,
                Executors.newSingleThreadExecutor(Thread.ofVirtual().name("feishu-panel-", 0).factory()),
                Executors.newSingleThreadExecutor(Thread.ofVirtual().name("feishu-answer-", 0).factory()));
    }

    /**
     * 测试缝（单 executor 口径）：两条链路共用同一 executor，退化为串行——
     * 既有单测注入同步 executor 时调用序列完全确定（PLAN §3.6）。
     */
    FeishuCardStreamer(FeishuCardApi api, String chatId, String triggerMsgId,
                       String cardId, String cardMsgId, Runnable onDone, ExecutorService sendExecutor) {
        this(api, chatId, triggerMsgId, cardId, cardMsgId, onDone, sendExecutor, sendExecutor);
    }

    /** 生产/双路测试缝：面板路与正文路各一个 executor。 */
    FeishuCardStreamer(FeishuCardApi api, String chatId, String triggerMsgId,
                       String cardId, String cardMsgId, Runnable onDone,
                       ExecutorService panelExecutor, ExecutorService answerExecutor) {
        this.api = api;
        this.chatId = chatId;
        this.triggerMsgId = triggerMsgId;
        this.cardId = cardId;
        this.cardMsgId = cardMsgId;
        this.onDone = onDone;
        this.panelExecutor = panelExecutor;
        this.answerExecutor = answerExecutor;
    }

    /** seq 分配（调用点恒在锁内取快照处，见 {@link #seqCounter} 注释）。 */
    private int nextSeq() {
        return seqCounter.incrementAndGet();
    }

    /**
     * 两步开卡工厂：CardKit 实体 + interactive 消息送达（引用触发消息，失败降级普通发送）。
     *
     * @return null=开卡失败（权限缺失/网络不通），dispatcher 应降级既有同步全文路径
     */
    static FeishuCardStreamer tryCreate(FeishuCardApi api, String chatId, String triggerMsgId, Runnable onDone) {
        FeishuCardApi.ApiResult created = api.createCard(FeishuCardJson.initialCard());
        if (!created.ok()) {
            log.warn("流式卡片创建失败（降级同步全文路径，请检查应用 cardkit:card 权限）: code={} msg={}",
                    created.code(), created.msg());
            return null;
        }
        FeishuCardApi.ApiResult sent = api.sendCardMessage(chatId, created.data(), triggerMsgId);
        if (!sent.ok()) {
            log.warn("流式卡片消息发送失败（降级同步全文路径）: code={} msg={}", sent.code(), sent.msg());
            return null;
        }
        return new FeishuCardStreamer(api, chatId, triggerMsgId, created.data(), sent.data(), onDone,
                Executors.newSingleThreadExecutor(Thread.ofVirtual().name("feishu-card-", 0).factory()));
    }

    // ==================== StreamCardObserver ====================

    @Override
    public void onToken(String token) {
        boolean flushPanelNow = false;
        boolean degraded;
        synchronized (lock) {
            if (done) {
                return;
            }
            fullText.append(token);
            answerBytes += token.getBytes(StandardCharsets.UTF_8).length;
            waitingModel = false; // 正文开始到达
            boolean phaseChanged = !PHASE_ANSWER.equals(phase);
            if (phaseChanged) {
                phase = PHASE_ANSWER;
                panelDirty = true;
                answerSentAt = Long.MIN_VALUE / 4; // 首个正文 token 立即写穿
            }
            degraded = streamingLost;
            if (!degraded) {
                long now = System.currentTimeMillis();
                if (now - answerSentAt >= answerFlushIntervalFor(answerBytes)) {
                    answerSentAt = now;
                    String content = FeishuCardJson.sanitizeImages(fullText.toString());
                    String card = cardId;
                    // seq 锁内分配：分配序 == 内容新旧序（正文路与面板路并发时靠它保单调）
                    int seq = nextSeq();
                    submitAnswer(() -> writeAnswerElement(card, content, seq));
                }
                // 正文阶段不变更面板，但首帧仍要刷一次：会话列表 summary 取自整卡 config，
                // 正文首行要进 summary 必须有整卡写（此后由 800ms 节流克制，不会每 token 刷）
                flushPanelNow = phaseChanged;
            } else {
                // streamingLost：answer 改由全卡刷新承载
                panelDirty = true;
            }
        }
        if (flushPanelNow || degraded) {
            flushPanel(false);
        }
    }

    private static long answerFlushIntervalFor(int answerBytes) {
        if (answerBytes > ANSWER_HUGE_BYTES) {
            return ANSWER_FLUSH_MS_HUGE;
        }
        if (answerBytes > ANSWER_LARGE_BYTES) {
            return ANSWER_FLUSH_MS_LARGE;
        }
        return ANSWER_FLUSH_MS;
    }

    @Override
    public void onThinking(String text) {
        boolean resumedFromTool;
        synchronized (lock) {
            if (done) {
                return;
            }
            if (curThinking.length() == 0) {
                curThinkingStart = System.nanoTime();
            }
            curThinking.append(text);
            // 工具反馈已回喂 → 模型刚恢复输出：低频状态变化（「等待模型继续」行消失），穿透节流
            resumedFromTool = waitingModel;
            waitingModel = false; // 模型在思考，不在等待
            boolean phaseChanged = !PHASE_THINKING.equals(phase);
            if (phaseChanged) {
                phase = PHASE_THINKING;
                panelSentAt = Long.MIN_VALUE / 4;
            }
            panelDirty = true;
        }
        // 思考是高频道（每 token 一次）：走 800ms 节流；首个思考（phase 变化）与工具恢复由高价值路径穿透
        flushPanel(resumedFromTool);
    }

    @Override
    public void onBeforeTool() {
        synchronized (lock) {
            if (done) {
                return;
            }
            // 复刻 hub.ensureParagraphBreak 判定：全文非空且不以空行结尾才补（避免双空行）
            int len = fullText.length();
            if (len == 0) {
                return;
            }
            if (fullText.charAt(len - 1) == '\n') {
                if (len >= 2 && fullText.charAt(len - 2) == '\n') {
                    return;
                }
                fullText.append('\n');
            } else {
                fullText.append("\n\n");
            }
        }
    }

    @Override
    public void onToolCall(String id, String name, String args, int round) {
        synchronized (lock) {
            if (done) {
                return;
            }
            // 工具边界 = 推理轮边界：先归档当前思考轮（picoclaw FinalizeReasoning 同点）
            finalizeCurrentRoundLocked();
            pendingTools.put(id == null ? name : id, new FeishuCardJson.ToolStep(name, args, null, null, false, 0));
            runningToolName = name;
            runningToolArgs = args;
            waitingModel = false;
            boolean phaseChanged = !PHASE_THINKING.equals(phase);
            if (phaseChanged) {
                phase = PHASE_THINKING;
            }
            panelSentAt = Long.MIN_VALUE / 4; // 工具开始是低频高价值状态变化，穿透节流立即上卡
            panelDirty = true;
        }
        flushPanel(true);
    }

    @Override
    public void onToolResult(String id, String name, String output, Long durationMs) {
        synchronized (lock) {
            if (done) {
                return;
            }
            FeishuCardJson.ToolStep started = pendingTools.remove(id == null ? name : id);
            if (started == null) {
                started = removePendingByNameLocked(name); // 上游缺 id 的兜底口径：按名配对
            }
            String args = started == null ? null : started.args();
            doneTools.add(new FeishuCardJson.ToolStep(name, args, output, durationMs,
                    FeishuCardJson.looksLikeToolError(output), ++timelineSeq));
            if (pendingTools.isEmpty()) {
                runningToolName = null;
                runningToolArgs = null;
                // 反馈已回喂，模型消化中（picoclaw「等待模型继续…」，下一思考/正文 token 清除）
                waitingModel = true;
            } else {
                FeishuCardJson.ToolStep last = lastPendingLocked();
                runningToolName = last.name();
                runningToolArgs = last.args();
            }
            // 确认已被处理（批准/拒绝/超时）：工具结果覆盖提示行；队列里同 id 的条目一并出队，
            // 队列还有下一条则立即顶上（超时自动拒绝也走这里，队首不会悬挂到 60s 后才更新）
            boolean queueAdvanced = settleConfirmFromQueueLocked(null);
            if (!queueAdvanced) {
                confirmNote = null;
            }
            panelSentAt = Long.MIN_VALUE / 4;
            panelDirty = true;
        }
        flushPanel(true);
    }

    private FeishuCardJson.ToolStep removePendingByNameLocked(String name) {
        for (Map.Entry<String, FeishuCardJson.ToolStep> e : pendingTools.entrySet()) {
            if (Objects.equals(e.getValue().name(), name)) {
                return pendingTools.remove(e.getKey());
            }
        }
        return null;
    }

    private FeishuCardJson.ToolStep lastPendingLocked() {
        FeishuCardJson.ToolStep last = null;
        for (FeishuCardJson.ToolStep p : pendingTools.values()) {
            last = p;
        }
        return last;
    }

    /** 归档当前思考轮（文本非空才归档）：边界 = 工具调用开始 / 回合终态。 */
    private void finalizeCurrentRoundLocked() {
        String text = curThinking.toString().strip();
        long durationMs = curThinkingStart == 0 ? 0 : (System.nanoTime() - curThinkingStart) / 1_000_000L;
        curThinking.setLength(0);
        curThinkingStart = 0;
        if (text.isEmpty()) {
            return;
        }
        doneRounds.add(new FeishuCardJson.ReasoningRound(text, durationMs, ++timelineSeq));
    }

    @Override
    public void onRound(int round) {
        synchronized (lock) {
            if (done) {
                return;
            }
            roundCount = Math.max(roundCount, round);
            panelSentAt = Long.MIN_VALUE / 4;
            panelDirty = true;
        }
        flushPanel(true);
    }

    /** 折叠进度：compacting 时把状态写进面板提示行（折叠同步挡回合，无此提示卡片像卡死）；
     *  结束态（compacted/failed/degraded）清提示。低频事件穿透节流，走面板常规刷新。 */
    @Override
    public void onCompaction(String phase, int messageCount, int estTokens) {
        synchronized (lock) {
            if (done) {
                return;
            }
            if ("compacting".equals(phase)) {
                compactionNote = "🧹 正在折叠会话记忆（" + messageCount + " 条 ≈" + estTokens + " tok）…";
            } else if (phase != null) {
                compactionNote = null;
            } else {
                return;
            }
            panelSentAt = Long.MIN_VALUE / 4;
            panelDirty = true;
            waitingModel = "compacting".equals(phase) ? false : waitingModel;
        }
        flushPanel(true);
    }

    /** 生成中插话上卡：面板推一行「📩 已插话」标记（对齐桌面气泡插话标记；流收尾自然清）。
     *  追加到 confirmationNote 通道展示，多条插话累积（最多 3 条防面板爆行）。 */
    @Override
    public void onInterjection(String text) {
        synchronized (lock) {
            if (done) {
                return;
            }
            String head = text == null ? "" : text.strip().replaceAll("\\s+", " ");
            if (head.length() > 40) {
                head = head.substring(0, 40) + "…";
            }
            String line = "📩 已插话：" + head;
            if (interjectionNotes.contains(line)) {
                return;
            }
            interjectionNotes.addLast(line);
            while (interjectionNotes.size() > 3) {
                interjectionNotes.removeFirst();
            }
            panelSentAt = Long.MIN_VALUE / 4;
            panelDirty = true;
        }
        flushPanel(true);
    }

    @Override
    public void onUsage(Map<String, Object> usage) {
        if (usage == null) {
            return;
        }
        synchronized (lock) {
            if (done) {
                return;
            }
            Object model = usage.get("model");
            if (model instanceof String m && !m.isBlank()) {
                usageModel = m;
            }
            Object effort = usage.get("reasoningEffort");
            usageEffort = effort instanceof String e ? e : "";
            usageInputTokens = asLong(usage.get("inputTokens"));
            usageOutputTokens = asLong(usage.get("outputTokens"));
            usageCachedTokens = asLong(usage.get("cachedTokens"));
            usageContextTokens = asLong(usage.get("contextTokens"));
            usageContextWindow = asLong(usage.get("contextWindow"));
        }
        // 用量仅进封卡 footer，不触发面板刷新（事件紧跟 done，无中间展示价值）
    }

    /** Number 安全取值（fastjson2/SSE 载荷经手后可能 Integer/Long 混型）。 */
    private static Long asLong(Object v) {
        return v instanceof Number n ? n.longValue() : null;
    }

    @Override
    public void onConfirmRequired(String confirmId, String description, String kind) {
        log.info("收到确认请求: confirmId={} kind={} desc={}", confirmId, kind, description);
        synchronized (lock) {
            if (done) {
                log.info("卡片已收口，忽略确认请求: confirmId={}", confirmId);
                return;
            }
            String desc = description == null ? "" : description.replaceAll("\\s+", " ").trim();
            if (desc.length() > 80) {
                desc = desc.substring(0, 80) + "…";
            }
            // 重复确认（SSE 重放/对账补发）不重复入队
            if (curConfirmId != null && curConfirmId.equals(confirmId)) {
                return;
            }
            boolean duplicated = confirmQueue.stream().anyMatch(e -> e[0].equals(confirmId));
            if (!duplicated) {
                if (confirmQueue.size() >= MAX_CONFIRM_QUEUE) {
                    confirmOverflow++;
                    log.warn("确认队列已满（{}），新确认只记入卡面溢出提示: confirmId={}", MAX_CONFIRM_QUEUE, confirmId);
                } else {
                    confirmQueue.addLast(new String[] {confirmId, desc});
                }
            }
            refreshConfirmPanelLocked();
        }
        flushPanel(true);
    }

    /** 按队列状态刷新确认提示行与队首 id（锁内）。队满溢出记数提示，不丢单。 */
    private void refreshConfirmPanelLocked() {
        if (confirmQueue.isEmpty()) {
            confirmNote = null;
            curConfirmId = null;
        } else {
            String[] head = confirmQueue.peekFirst();
            curConfirmId = head[0];
            String headDesc = head[1];
            int total = confirmQueue.size();
            String position = total > 1 ? "（待确认 1/" + total + "）" : "";
            StringBuilder note = new StringBuilder("⚠ 等待确认" + position + "：" + headDesc
                    + "（回复「批准」或「拒绝」）");
            // 队列满后新到的确认不再进队：卡面如实提示，等文本回执按 createdAt 逐条消化
            if (confirmOverflow > 0) {
                note.append("\n另有 ").append(confirmOverflow).append(" 条待确认，回复「批准」逐条处理。");
            }
            confirmNote = note.toString();
        }
        boolean phaseChanged = !PHASE_THINKING.equals(phase);
        if (phaseChanged && curConfirmId != null) {
            phase = PHASE_THINKING;
        }
        panelSentAt = Long.MIN_VALUE / 4;
        panelDirty = true;
    }

    /**
     * 确认结束后的出队（锁内）：出队队首并刷新提示行；有下一条时上一条回执结果并入提示行首行。
     * 返回队列是否还有剩余（true=提示行已由 refreshConfirmPanelLocked 重建，调用方别再清空）。
     */
    private boolean settleConfirmFromQueueLocked(Boolean result) {
        if (curConfirmId == null && confirmQueue.isEmpty()) {
            return false;
        }
        confirmQueue.pollFirst();
        if (confirmQueue.size() < MAX_CONFIRM_QUEUE && confirmOverflow > 0) {
            confirmOverflow--;
        }
        refreshConfirmPanelLocked();
        String prefix = result == null ? null : (result ? "✓ 已批准" : "✗ 已拒绝");
        if (prefix != null && confirmNote != null) {
            confirmNote = prefix + "\n" + confirmNote;
        } else if (prefix != null) {
            confirmNote = prefix;
        }
        return !confirmQueue.isEmpty();
    }

    /**
     * 飞书卡片按钮回执（卡片交互回调经 FeishuChannel 调用）：按钮行换成结果文本。
     * 与桌面端 ConfirmPanel 的回执语义一致——批准后工具线程从 await 醒来继续执行。
     * 2026-12-26 项 3：队首出队、下一条自动顶上；只回执队首，非队首的回执（旧卡按钮）忽略。
     */
    public void onConfirmSettled(boolean approved) {
        synchronized (lock) {
            if (done || curConfirmId == null) {
                return;
            }
            settleConfirmFromQueueLocked(approved);
        }
        flushPanel(true);
    }

    /** 当前待回执的确认 id（卡片交互回调据此校验 value 里的 confirmId 是否仍有效）。 */
    public String pendingConfirmId() {
        synchronized (lock) {
            return curConfirmId;
        }
    }

    @Override
    public void onFinal(String fullTextOverride, String errorCode, String errorMessage) {
        // 终态快照（不可变捕获）在锁内取，封卡动作全部丢给 executor——调用线程绝不发网络（评审 P0-1）
        final String answer;
        final String header;
        final FeishuCardJson.PanelState state;
        final String footer;
        final boolean empty;
        final String card;
        final String msgId;
        final String fallbackText;
        synchronized (lock) {
            if (done) {
                return;
            }
            done = true;
            if (fullTextOverride != null) {
                fullText.setLength(0);
                fullText.append(fullTextOverride);
            }
            answer = FeishuCardJson.sanitizeImages(fullText.toString());
            finalizeCurrentRoundLocked(); // 末轮思考归档（picoclaw 封口口径）
            flushPendingToolsLocked(errorCode); // 终态时仍在跑的工具落成完成项，不悬挂「运行中」
            waitingModel = false;
            int toolTotal = doneTools.size();
            header = FeishuCardJson.panelHeader(roundCount, toolTotal, System.currentTimeMillis() - startAt);
            state = panelStateLocked();
            footer = footerFor(errorCode, errorMessage);
            empty = answer.isBlank() && !state.hasContent();
            card = cardId;
            msgId = cardMsgId;
            fallbackText = emptyFallbackText(errorCode, errorMessage);
            log.info("流式卡片收口: chat={} code={} chars={}", chatId, errorCode == null ? "ok" : errorCode, answer.length());
        }
        try {
            panelExecutor.execute(() -> sealTask(card, msgId, answer, header, state, footer,
                    empty, fallbackText));
        } catch (Exception e) {
            // executor 已不可用（理论不应发生）：同步兜底推进游标，卡片留在最后状态
            log.warn("封卡任务提交失败（游标就地推进）: {}", e.getMessage());
            safeRunDone();
        }
    }

    /** 终态仍在执行的工具：落成一条完成项（结果以「未回收」说明；异常终态标红 ✕）。 */
    private void flushPendingToolsLocked(String errorCode) {
        for (FeishuCardJson.ToolStep p : pendingTools.values()) {
            doneTools.add(new FeishuCardJson.ToolStep(p.name(), p.args(),
                    "（回合结束时仍在执行，结果未回收）", null, errorCode != null, ++timelineSeq));
        }
        pendingTools.clear();
        runningToolName = null;
        runningToolArgs = null;
    }

    // ==================== 封卡（executor 线程） ====================

    private void sealTask(String card, String msgId, String answer, String header,
                          FeishuCardJson.PanelState state, String footer, boolean empty, String fallbackText) {
        try {
            if (empty) {
                // 空卡：撤回代替封板（中断卡刷屏事故教训），按 errorCode 决定兜底文案
                FeishuCardApi.ApiResult del = api.deleteMessage(msgId);
                boolean cardCarriesText = false;
                if (!del.ok()) {
                    // 撤回失败（超撤回时限 / 已被撤回 / 权限不足）时卡片会永久停在
                    // 「正在思考…」——必须补一级终态改写，不能只留日志
                    log.warn("空卡撤回失败，改写终态卡兜底: code={} msg={}", del.code(), del.msg());
                    FeishuCardApi.ApiResult settled = api.updateCard(card,
                            FeishuCardJson.emptyFinalCard(fallbackText), nextSeq());
                    cardCarriesText = settled.ok();
                    if (!cardCarriesText) {
                        log.warn("空卡终态改写也失败（卡片可能残留旧状态）: code={} msg={}",
                                settled.code(), settled.msg());
                    }
                }
                // 卡面已承载文案时不再补发文本（否则同一条结果出现两次）
                if (fallbackText != null && !cardCarriesText) {
                    api.sendTextMessage(chatId, triggerMsgId, fallbackText);
                }
                return;
            }
            FeishuCardJson.ClampedAnswer clamped =
                    FeishuCardJson.clampWithRemainder(answer, FeishuCardJson.ANSWER_CARD_BUDGET,
                            "\n\n⏬ 内容过长，卡片内已截断；余下部分见后续消息");
            FeishuCardApi.ApiResult sealed = api.updateCard(card,
                    FeishuCardJson.finalCard(header, state, clamped.inCard(), footer), nextSeq());
            if (!sealed.ok() && sealed.code() == ALREADY_SEALED_CODE) {
                log.info("封卡遇已封板（在途更新竞态），吞掉");
                return;
            }
            if (!sealed.ok()) {
                // 兜底一：minimal 卡（无面板 12KB 硬预算）
                String minimal = FeishuCardJson.minimalFinalCard(
                        FeishuCardJson.clamp(answer, FeishuCardJson.MINIMAL_BUDGET, ""), footer);
                FeishuCardApi.ApiResult retried = api.updateCard(card, minimal, nextSeq());
                if (!retried.ok()) {
                    // 兜底二（HiMate 增补）：封卡彻底失败 → sendText 全文，B1 的「零反馈」绝不允许
                    log.error("封卡彻底失败，全文文本兜底: code={} msg={}", sealed.code(), sealed.msg());
                    api.sendTextMessage(chatId, triggerMsgId, answer);
                    return;
                }
                log.warn("封卡被拒，minimal 卡兜底成功: code={} msg={}", sealed.code(), sealed.msg());
                // minimal 只带首段，余量从硬预算切点重算补发
                String rest = FeishuCardJson.clampWithRemainder(answer, FeishuCardJson.MINIMAL_BUDGET, "").remainder();
                deliverRemainder(rest);
            } else {
                deliverRemainder(clamped.remainder());
            }
            // 关流式 + summary（失败不回滚封卡：卡片已是终态，仅 summary 缺失）
            FeishuCardApi.ApiResult closed = api.cardSettings(card,
                    FeishuCardJson.settingsPayload(false, FeishuCardJson.summaryOf(answer)), nextSeq());
            if (!closed.ok()) {
                log.warn("closeStreaming 失败（卡片已封，忽略）: code={} msg={}", closed.code(), closed.msg());
            }
        } catch (Exception e) {
            log.error("封卡任务异常，全文文本兜底", e);
            try {
                if (!empty) {
                    api.sendTextMessage(chatId, triggerMsgId, answer);
                }
            } catch (Exception ignore) {
                // 终极兜底也失败：只能日志留痕（理论到不了这里）
            }
        } finally {
            safeRunDone();
            // 两路都收：面板路在封卡后无后续写；正文路可能还有末尾元素写在途中
            panelExecutor.shutdown();
            if (answerExecutor != panelExecutor) {
                answerExecutor.shutdown();
            }
        }
    }

    private void deliverRemainder(String remainder) {
        if (remainder == null || remainder.isBlank()) {
            return;
        }
        FeishuCardApi.ApiResult r = api.sendTextMessage(chatId, null, remainder);
        if (!r.ok()) {
            log.warn("超长余量补发失败: code={} msg={}", r.code(), r.msg());
        }
    }

    // ==================== 流式更新（executor 线程） ====================

    private void writeAnswerElement(String card, String content, int seq) {
        FeishuCardApi.ApiResult r = api.elementContent(card, FeishuCardJson.ANSWER_ELEMENT_ID, content, seq);
        if (r.ok()) {
            return;
        }
        if (r.code() == ALREADY_SEALED_CODE) {
            return;
        }
        if (r.code() == STREAMING_CLOSED_CODE) {
            // 200850：重开流式（settings API）→ 重试一次 → 仍败则降级。
            // reopen 走面板路：settings 与整卡写同属卡片元数据变更，串行执行避免互相覆盖
            FeishuCardApi.ApiResult reopen = reopenStreaming(card);
            if (reopen.ok()) {
                FeishuCardApi.ApiResult retry = api.elementContent(card,
                        FeishuCardJson.ANSWER_ELEMENT_ID, content, nextSeq());
                if (retry.ok()) {
                    log.info("流式模式已重开，打字机恢复: chat={}", chatId);
                    return;
                }
            }
            markStreamingLost(r);
            return;
        }
        log.warn("answer 元素写失败（下次写遇携带全文自愈）: code={} msg={}", r.code(), r.msg());
    }

    private void markStreamingLost(FeishuCardApi.ApiResult cause) {
        synchronized (lock) {
            if (streamingLost || done) {
                return;
            }
            streamingLost = true;
            panelDirty = true;
            panelSentAt = Long.MIN_VALUE / 4;
        }
        log.warn("流式模式丢失，降级全卡刷新承载正文: chat={} code={} msg={}", chatId, cause.code(), cause.msg());
        flushPanel(true);
    }

    /**
     * 面板刷新调度（调用方线程只判定「要不要刷」；JSON 构建与网络都在 executor）。
     *
     * @param highValue 低频高价值事件（工具边界/轮次/折叠/插话/确认）：穿透节流立即上卡；
     *                  思考流传 false 走 {@link #PANEL_FLUSH_MS} 节流
     */
    private void flushPanel(boolean highValue) {
        synchronized (lock) {
            if (done || cardId == null) {
                return;
            }
            boolean phaseChanged = !Objects.equals(phase, renderedPhase);
            long now = System.currentTimeMillis();
            if (!panelDirty && !phaseChanged) {
                return;
            }
            if (!highValue && !phaseChanged && now - panelSentAt < PANEL_FLUSH_MS) {
                return;
            }
            if (!hasPanelContentLocked() && !phaseChanged && !streamingLost) {
                return;
            }
            panelSentAt = now;
            panelDirty = false;
            renderedPhase = phase;
        }
        if (!panelScheduled.compareAndSet(false, true)) {
            return; // 已有刷新在排队：它执行时取最新快照，本次状态不丢
        }
        if (!submitPanel(this::runPanelUpdate)) {
            panelScheduled.set(false);
            // executor 已 shutdown：上面已把 panelDirty 清成 false，不回滚则面板停在旧快照
            // 且不再触发刷新（封卡前的最后一次状态会静默丢失）
            synchronized (lock) {
                panelDirty = true;
            }
        }
    }

    /** executor 线程：取最新快照（排队期间并入的新状态）→ 整卡写。seq 与快照同刻在锁内分配。 */
    private void runPanelUpdate() {
        panelScheduled.set(false); // 先放开：本次网络期间的新事件可再排一次
        final String card;
        final String json;
        final int seq;
        synchronized (lock) {
            if (done || cardId == null) {
                return;
            }
            card = cardId;
            String answerSnapshot = FeishuCardJson.sanitizeImages(fullText.toString());
            // summary 跟随正文首行（正文为空时 summaryOf 返回「已完成」以外的空态由配置回退处理）
            String summary = answerSnapshot.isBlank() ? null : FeishuCardJson.summaryOf(answerSnapshot);
            json = FeishuCardJson.refreshCard(phase, FeishuCardJson.panelHeader(roundCount,
                    doneTools.size() + pendingTools.size(),
                    System.currentTimeMillis() - startAt),
                    panelStateLocked(), answerSnapshot, streamingLost, summary);
            seq = nextSeq();
        }
        FeishuCardApi.ApiResult r = api.updateCard(card, json, seq);
        log.info("面板刷新结果: code={} ok={} msg={} hasConfirm={}", r.code(), r.ok(), r.msg(),
                json.contains("himateConfirmId"));
        if (!r.ok() && r.code() != ALREADY_SEALED_CODE) {
            log.warn("面板刷新失败（answer 流不受影响）: code={} msg={}", r.code(), r.msg());
        }
    }

    // ==================== 状态快照（锁内） ====================

    private boolean hasPanelContentLocked() {
        return !doneRounds.isEmpty() || !doneTools.isEmpty() || !pendingTools.isEmpty()
                || curThinking.length() != 0 || confirmNote != null;
    }

    /** 面板状态快照（锁内拷出，不可变；刷新卡/封卡共用，构建侧按文本预算梯降重建）。 */
    private FeishuCardJson.PanelState panelStateLocked() {
        return new FeishuCardJson.PanelState(List.copyOf(doneRounds), List.copyOf(doneTools),
                runningToolName, runningToolArgs, curThinking.toString(), waitingModel, confirmNote,
                compactionNote, List.copyOf(interjectionNotes), curConfirmId);
    }

    private String footerFor(String errorCode, String errorMessage) {
        if (errorCode == null) {
            return FeishuCardJson.completedFooter(usageModel, usageEffort, usageInputTokens,
                    usageOutputTokens, usageCachedTokens, usageContextTokens, usageContextWindow,
                    roundCount, doneTools.size(),
                    System.currentTimeMillis() - startAt);
        }
        switch (errorCode) {
            case "USER_STOPPED":
                return "<font color='grey'>⚠ 已停止 · 可发『继续』接着做</font>";
            case "REPEAT_LOOP_ABORTED":
                return "<font color='orange-300'>⚠ 死循环已熔断终止 · 发『继续』接着做</font>";
            case "BUDGET_EXHAUSTED":
            case "UPSTREAM_TRANSIENT":
            case "OUTPUT_TRUNCATED":
                return "<font color='orange-300'>⚠ 进度已保留 · 发『继续』接着做</font>";
            default:
                String msg = errorMessage == null ? "" : errorMessage.replaceAll("\\s+", " ").trim();
                if (msg.length() > 200) {
                    msg = msg.substring(0, 200) + "…";
                }
                return "<font color='red'>⚠ " + (msg.isEmpty() ? errorCode : "出错：" + msg) + "</font>";
        }
    }

    /** 空卡兜底文案：SESSION_BUSY → 忙文案；USER_STOPPED → 静默（「停止」命令有独立回执）；其余 → 错误文案；正常完成空输出 → 占位说明（评审 P0-3）。 */
    private String emptyFallbackText(String errorCode, String errorMessage) {
        if ("USER_STOPPED".equals(errorCode)) {
            return null;
        }
        if ("SESSION_BUSY".equals(errorCode)) {
            return errorMessage == null ? "该会话正在处理上一个请求，请稍候再发送。" : errorMessage;
        }
        if (errorCode == null) {
            return "（本轮没有产出可见回复）";
        }
        return errorMessage == null || errorMessage.isBlank() ? ("出错了：" + errorCode) : errorMessage;
    }

    // ==================== 基础设施 ====================

    /** 提交到面板路；拒绝（已 shutdown）时返回 false（中间更新自愈，终态路径另有同步兜底）。 */
    private boolean submitPanel(Runnable task) {
        try {
            panelExecutor.execute(task);
            return true;
        } catch (Exception e) {
            log.warn("面板任务提交失败（丢弃）: {}", e.getMessage());
            return false;
        }
    }

    /** 提交到正文路；拒绝时返回 false（打字机中间帧丢弃无害，封卡会补全量）。 */
    private boolean submitAnswer(Runnable task) {
        try {
            answerExecutor.execute(task);
            return true;
        } catch (Exception e) {
            log.warn("正文写任务提交失败（丢弃）: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 重开流式模式（200850 恢复）：直接在正文路 executor 线程上同步执行。
     *
     * <p>不投递到面板路再等待——两路共用一个 executor 的测试缝下会自我死锁。
     * 调用点本身已在 executor 线程上（绝不占 token 回调线程），同步等待无副作用；
     * token 与整卡写即便交错，config 恒携带 streaming_mode=true，不会把流式再关回去。
     */
    private FeishuCardApi.ApiResult reopenStreaming(String card) {
        return api.cardSettings(card, FeishuCardJson.settingsPayload(true, null), nextSeq());
    }

    private void safeRunDone() {
        if (onDone == null) {
            return;
        }
        try {
            onDone.run();
        } catch (Exception e) {
            log.warn("流式回合收尾回调（游标推进）失败: {}", e.getMessage());
        }
    }
}
