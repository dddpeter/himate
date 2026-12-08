package top.dddpeter.himate.channel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.dddpeter.himate.service.StreamCardObserver;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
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
 * <p>线程纪律（仓库铁律）：回调线程（TokenStream 回调 / dispatch / cancelStream 调用方）只在
 * {@code synchronized(lock)} 内做状态更新 + 构建 JSON + submit，<b>绝不发网络</b>；全部 CardKit
 * 调用在 per-streamer 单线程虚拟线程 executor 上严格 FIFO 执行，seq 在执行时刻分配
 * （单线程执行序==分配序，严格递增；比 picoclaw 的入队分配少一个乱序窗口）。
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
    private final ExecutorService sendExecutor;
    private final Object lock = new Object();
    /** seq 在执行时刻分配（executor 单线程 FIFO：执行序==分配序，严格递增不乱序）。 */
    private final AtomicInteger seqCounter = new AtomicInteger();

    // —— 以下状态由 lock 保护 ——
    private final String cardId;
    private final String cardMsgId;
    private final StringBuilder fullText = new StringBuilder();
    private final StringBuilder curThinking = new StringBuilder();
    private final List<String> doneToolLines = new ArrayList<>();
    private String runningToolLine;
    private String confirmNote;
    private int roundCount;
    private int answerBytes;
    /** 回合用量（onUsage 落入，封卡 footer 展示；全部可空=上游未返回）。 */
    private String usageModel;
    private String usageEffort;
    private Long usageInputTokens;
    private Long usageOutputTokens;
    private Long usageCachedTokens;
    private Long usageContextTokens;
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
                Executors.newSingleThreadExecutor(Thread.ofVirtual().name("feishu-card-", 0).factory()));
    }

    /** 测试缝：注入同步 executor 使网络调用在调用线程内联执行，调用序列完全确定（PLAN §3.6）。 */
    FeishuCardStreamer(FeishuCardApi api, String chatId, String triggerMsgId,
                       String cardId, String cardMsgId, Runnable onDone, ExecutorService sendExecutor) {
        this.api = api;
        this.chatId = chatId;
        this.triggerMsgId = triggerMsgId;
        this.cardId = cardId;
        this.cardMsgId = cardMsgId;
        this.onDone = onDone;
        this.sendExecutor = sendExecutor;
    }

    /** seq 在执行时刻分配（单线程 FIFO：执行序==分配序，严格递增不乱序）。 */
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
        synchronized (lock) {
            if (done) {
                return;
            }
            fullText.append(token);
            answerBytes += token.getBytes(StandardCharsets.UTF_8).length;
            boolean phaseChanged = !PHASE_ANSWER.equals(phase);
            if (phaseChanged) {
                phase = PHASE_ANSWER;
                panelDirty = true;
                answerSentAt = Long.MIN_VALUE / 4; // 首个正文 token 立即写穿
            }
            if (!streamingLost) {
                long now = System.currentTimeMillis();
                if (now - answerSentAt < answerFlushIntervalFor(answerBytes)) {
                    return;
                }
                answerSentAt = now;
                String content = FeishuCardJson.sanitizeImages(fullText.toString());
                String card = cardId;
                submit(() -> writeAnswerElement(card, content));
                return;
            }
            // streamingLost：answer 改由全卡刷新承载
            panelDirty = true;
        }
        flushPanel(false);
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
        synchronized (lock) {
            if (done) {
                return;
            }
            curThinking.append(text);
            boolean phaseChanged = !PHASE_THINKING.equals(phase);
            if (phaseChanged) {
                phase = PHASE_THINKING;
                panelSentAt = Long.MIN_VALUE / 4;
            }
            panelDirty = true;
        }
        flushPanel(true);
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
            runningToolLine = FeishuCardJson.toolLine(name, args, true, null);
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
            runningToolLine = null;
            doneToolLines.add(FeishuCardJson.toolLine(name, null, false, durationMs));
            confirmNote = null; // 确认已被处理（批准/拒绝/超时），提示行由工具结果覆盖
            panelSentAt = Long.MIN_VALUE / 4;
            panelDirty = true;
        }
        flushPanel(true);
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

    @Override
    public void onUsage(java.util.Map<String, Object> usage) {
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
        }
        // 用量仅进封卡 footer，不触发面板刷新（事件紧跟 done，无中间展示价值）
    }

    /** Number 安全取值（fastjson2/SSE 载荷经手后可能 Integer/Long 混型）。 */
    private static Long asLong(Object v) {
        return v instanceof Number n ? n.longValue() : null;
    }

    @Override
    public void onConfirmRequired(String confirmId, String description, String kind) {
        synchronized (lock) {
            if (done) {
                return;
            }
            String desc = description == null ? "" : description.replaceAll("\\s+", " ").trim();
            if (desc.length() > 80) {
                desc = desc.substring(0, 80) + "…";
            }
            confirmNote = "⚠ 等待确认：" + desc + "（请在 HiMate 本地窗口批准）";
            boolean phaseChanged = !PHASE_THINKING.equals(phase);
            if (phaseChanged) {
                phase = PHASE_THINKING;
            }
            panelSentAt = Long.MIN_VALUE / 4;
            panelDirty = true;
        }
        flushPanel(true);
    }

    @Override
    public void onFinal(String fullTextOverride, String errorCode, String errorMessage) {
        // 终态快照（不可变捕获）在锁内取，封卡动作全部丢给 executor——调用线程绝不发网络（评审 P0-1）
        final String answer;
        final String header;
        final List<String> lines;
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
            int toolTotal = doneToolLines.size() + (runningToolLine != null ? 1 : 0);
            header = FeishuCardJson.panelHeader(roundCount, toolTotal, System.currentTimeMillis() - startAt);
            lines = panelLinesLocked();
            footer = footerFor(errorCode, errorMessage);
            empty = answer.isBlank() && lines.isEmpty();
            card = cardId;
            msgId = cardMsgId;
            fallbackText = emptyFallbackText(errorCode, errorMessage);
            log.info("流式卡片收口: chat={} code={} chars={}", chatId, errorCode == null ? "ok" : errorCode, answer.length());
        }
        try {
            sendExecutor.execute(() -> sealTask(card, msgId, answer, header, lines, footer, empty, fallbackText));
        } catch (Exception e) {
            // executor 已不可用（理论不应发生）：同步兜底推进游标，卡片留在最后状态
            log.warn("封卡任务提交失败（游标就地推进）: {}", e.getMessage());
            safeRunDone();
        }
    }

    // ==================== 封卡（executor 线程） ====================

    private void sealTask(String card, String msgId, String answer, String header, List<String> lines,
                          String footer, boolean empty, String fallbackText) {
        try {
            if (empty) {
                // 空卡：撤回代替封板（中断卡刷屏事故教训），按 errorCode 决定兜底文案
                FeishuCardApi.ApiResult del = api.deleteMessage(msgId);
                if (!del.ok()) {
                    log.warn("空卡撤回失败（卡片保留）: code={} msg={}", del.code(), del.msg());
                }
                if (fallbackText != null) {
                    api.sendTextMessage(chatId, triggerMsgId, fallbackText);
                }
                return;
            }
            FeishuCardJson.ClampedAnswer clamped =
                    FeishuCardJson.clampWithRemainder(answer, FeishuCardJson.ANSWER_CARD_BUDGET,
                            "\n\n⏬ 内容过长，卡片内已截断；余下部分见后续消息");
            FeishuCardApi.ApiResult sealed = api.updateCard(card,
                    FeishuCardJson.finalCard(header, lines, clamped.inCard(), footer), nextSeq());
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
            sendExecutor.shutdown();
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

    private void writeAnswerElement(String card, String content) {
        FeishuCardApi.ApiResult r = api.elementContent(card, FeishuCardJson.ANSWER_ELEMENT_ID, content, nextSeq());
        if (r.ok()) {
            return;
        }
        if (r.code() == ALREADY_SEALED_CODE) {
            return;
        }
        if (r.code() == STREAMING_CLOSED_CODE) {
            // 200850：重开流式（settings API）→ 重试一次 → 仍败则降级
            FeishuCardApi.ApiResult reopen = api.cardSettings(card,
                    FeishuCardJson.settingsPayload(true, null), nextSeq());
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

    private void flushPanel(boolean phaseForced) {
        final String card;
        final String json;
        synchronized (lock) {
            if (done || cardId == null) {
                return;
            }
            boolean phaseChanged = phaseForced || !Objects.equals(phase, renderedPhase);
            long now = System.currentTimeMillis();
            if (!panelDirty && !phaseChanged) {
                return;
            }
            if (!phaseChanged && now - panelSentAt < PANEL_FLUSH_MS) {
                return;
            }
            if (!hasPanelContentLocked() && !phaseChanged && !streamingLost) {
                return;
            }
            panelSentAt = now;
            panelDirty = false;
            renderedPhase = phase;
            card = cardId;
            json = FeishuCardJson.refreshCard(phase, FeishuCardJson.panelHeader(roundCount,
                    doneToolLines.size() + (runningToolLine != null ? 1 : 0),
                    System.currentTimeMillis() - startAt),
                    panelLinesLocked(), FeishuCardJson.sanitizeImages(fullText.toString()), streamingLost);
        }
        final String payload = json;
        submit(() -> {
            FeishuCardApi.ApiResult r = api.updateCard(card, payload, nextSeq());
            if (!r.ok() && r.code() != ALREADY_SEALED_CODE) {
                log.warn("面板刷新失败（answer 流不受影响）: code={} msg={}", r.code(), r.msg());
            }
        });
    }

    // ==================== 状态快照（锁内） ====================

    private boolean hasPanelContentLocked() {
        return !doneToolLines.isEmpty() || runningToolLine != null
                || !curThinking.isEmpty() || confirmNote != null;
    }

    /** 面板内容行：确认提示 → 思考块 → 折叠提示 → 工具时间线（运行中行尾插）。超限丢最旧。 */
    private List<String> panelLinesLocked() {
        List<String> lines = new ArrayList<>();
        if (confirmNote != null) {
            lines.add(confirmNote);
        }
        String thinking = FeishuCardJson.thinkingBlock(curThinking.toString());
        if (thinking != null) {
            lines.add(thinking);
        }
        List<String> tools = doneToolLines;
        int overflow = tools.size() - FeishuCardJson.MAX_PANEL_LINES + (runningToolLine != null ? 1 : 0);
        if (overflow > 0) {
            lines.add("⚡ 已折叠：" + overflow + " 项早期过程");
            tools = tools.subList(tools.size() - FeishuCardJson.MAX_PANEL_LINES, tools.size());
        }
        lines.addAll(tools);
        if (runningToolLine != null) {
            lines.add(runningToolLine);
        }
        return lines;
    }

    private String footerFor(String errorCode, String errorMessage) {
        int toolTotal = doneToolLines.size() + (runningToolLine != null ? 1 : 0);
        String tail = roundCount + " 轮 · " + toolTotal + " 次工具 · 耗时 "
                + (System.currentTimeMillis() - startAt) / 1000 + "s";
        if (errorCode == null) {
            // 用量段（模型/强度/↑↓token/缓存/上下文）缺项优雅省略
            String stats = FeishuCardJson.usageStats(usageModel, usageEffort, usageInputTokens,
                    usageOutputTokens, usageCachedTokens, usageContextTokens);
            return "<font color='grey'>✓ 已完成 · " + stats + " · " + tail + "</font>";
        }
        switch (errorCode) {
            case "USER_STOPPED":
                return "<font color='grey'>⚠ 已停止（可发『继续』接着做）</font>";
            case "BUDGET_EXHAUSTED":
            case "UPSTREAM_TRANSIENT":
                return "<font color='orange-300'>⚠ 进度已保留，发『继续』接着做</font>";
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

    /** 提交到单线程 executor；拒绝（已 shutdown）时仅丢弃（中间更新自愈，终态路径另有同步兜底）。 */
    private void submit(Runnable task) {
        try {
            sendExecutor.execute(task);
        } catch (Exception e) {
            log.warn("卡片任务提交失败（丢弃）: {}", e.getMessage());
        }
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
