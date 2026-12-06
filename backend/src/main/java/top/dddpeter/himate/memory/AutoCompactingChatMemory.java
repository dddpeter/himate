package top.dddpeter.himate.memory;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.dddpeter.himate.llm.MessageSanitizer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

/**
 * 自动压缩会话记忆：按顺序保留全部消息，估算 token 超阈值时把旧轮次摘要成一条 AiMessage
 * 塞回头部，尾部保留最近 KEEP_RECENT 条原文。
 *
 * <p>对比 MessageWindowChatMemory 的按条数硬丢（失忆），本实现丢内容前先浓缩；被压缩的原文
 * 整段归档进 {@link MemoryCheckpointStore}（检查点），模型可用 {@link HistoryRecallTools}
 * 回头查细节。长期事实仍由 userMemoryTools 链路写 ~/.himate/MEMORY.md，两者互补。
 *
 * <p>触发时机：估算 token（{@link ChatMessageText#fullText} 全文，≈4 字符/token）超阈值即在
 * {@link #add} 内<b>同步</b>压缩。框架每次调模型前都会 add（工具结果、新用户消息），所以压缩
 * 一定赶在下一次模型请求之前完成。摘要失败则保留原窗口并退避 {@link #COMPACT_FAILURE_BACKOFF_MS}。
 *
 * <p>工具调用序列（AiMessage+toolRequests → ToolExecutionResultMessage）不跨压缩边界切开。
 * 缺 id 的工具调用/结果在 add 时就地补齐，恢复历史与 LLM 失败后可用 {@link #sanitize()}
 * 修复畸形序列（详见 {@link MessageSanitizer}），避免会话被「messages 参数非法」类错误卡死。
 */
public class AutoCompactingChatMemory implements ChatMemory {

    private static final Logger log = LoggerFactory.getLogger(AutoCompactingChatMemory.class);

    /** 兜底硬上限（条数，含 system）：压缩失败/滞后时的最后防线。 */
    static final int HARD_MAX_MESSAGES = 200;
    /** 压缩后保留的最近原文条数（不参与摘要）。 */
    static final int KEEP_RECENT = 8;

    /** token 估算常数：每 4 字符 ≈ 1 token + 每条固定开销。 */
    static final int CHARS_PER_TOKEN = 4;
    static final int PER_MESSAGE_OVERHEAD = 8;
    /** 单块摘要输入字符预算（超出分块，防摘要请求自身爆窗）。 */
    static final int SUMMARY_INPUT_CHARS = 60_000;
    /** 单次压缩最多做几块摘要：首块（含上一轮摘要）+ 最近的若干块；中间的块只归档不进摘要。 */
    static final int MAX_SUMMARY_CHUNKS = 4;
    /** 摘要失败后的冷却期：期间不再尝试，避免每条消息都打一次模型。 */
    static final long COMPACT_FAILURE_BACKOFF_MS = 60_000L;
    /**
     * 单次压缩（全部分块合计）的时间上限。压缩在 {@code add()} 里同步执行、挡着下一次模型请求，
     * 摘要模型迟迟不回时不能让整轮聊天跟着等：超时按压缩失败处理（窗口不动、退避后再试）。
     * 取值要小于前端 SSE 的 5 分钟超时。
     */
    static final long SUMMARY_TIMEOUT_MS = 120_000L;
    /** 摘要调用线程池：有界，避免超时后线程无限泄漏；队列满时拒绝（按摘要失败处理）。 */
    private static final int SUMMARY_POOL_SIZE = 4;
    private static final int SUMMARY_QUEUE_CAPACITY = 16;
    private static final java.util.concurrent.ExecutorService SUMMARY_EXECUTOR =
            new java.util.concurrent.ThreadPoolExecutor(
                    SUMMARY_POOL_SIZE, SUMMARY_POOL_SIZE, 60L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(SUMMARY_QUEUE_CAPACITY),
                    r -> {
                        Thread t = new Thread(r, "memory-summary");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    static final String SUMMARY_HEAD = "【历史对话摘要】以下是本会话较早对话的浓缩，作为背景知识使用";

    private static final String SUMMARY_PROMPT = """
            请把以下 AI 助手对话记录浓缩为一段简洁摘要，供后续对话作为背景知识使用。
            要求：
            - 保留关键事实、决定、用户偏好、未完成的任务与结论
            - 保留执行过的关键操作及其结果（命令/工具做了什么、结论是什么）、涉及的文件路径、数字与报错
            - 若记录开头已有【历史对话摘要】，合并保留其中仍然有效的要点
            - 忽略寒暄与重复内容，按主题分条陈述，总长不超过 600 字
            - 直接输出摘要正文，不要任何前后缀说明

            【对话记录】
            %s""";

    /** 压缩进度事件（编排层转成 SSE notice）：phase ∈ compacting / compacted / compaction_failed。 */
    public record CompactionEvent(String phase, int messageCount, int estTokens,
                                  int keptCount, int estTokensAfter, int checkpointSeq) {}

    /** 压缩进度监听（可为 null）。 */
    @FunctionalInterface
    public interface CompactionListener {
        void onCompaction(CompactionEvent event);
    }

    /**
     * 计算保留区起点：从「倒数 keep 条」向前扩，保证保留区内每个
     * ToolExecutionResultMessage 的请求 AiMessage 也落在保留区内（工具序列不跨边界切开），
     * 且不越过 lowerBound（system 之后的第一个旧消息位置）。
     */
    private static int recentStart(List<ChatMessage> list, int keep, int lowerBound) {
        int start = Math.max(list.size() - keep, lowerBound);
        // 向前扩：保留区内任一 tool result 的请求仍在保留区外 → 边界前移直到请求入内
        while (start > lowerBound && hasOrphanResultBefore(list, start)) {
            start--;
        }
        return start;
    }

    /** 保留区 [start, end) 内是否存在请求不在保留区内的 tool result。 */
    private static boolean hasOrphanResultBefore(List<ChatMessage> list, int start) {
        for (int i = start; i < list.size(); i++) {
            if (list.get(i) instanceof ToolExecutionResultMessage tr) {
                boolean requestInside = false;
                for (int j = start; j < i; j++) {
                    if (list.get(j) instanceof AiMessage am && am.toolExecutionRequests().stream()
                            .anyMatch(r -> r.id() != null && r.id().equals(tr.id()))) {
                        requestInside = true;
                        break;
                    }
                }
                if (!requestInside) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 最后一条 UserMessage 的下标（不含 system 区；没有则 -1）——当前回合的起点。 */
    private static int lastUserMessageIndex(List<ChatMessage> list) {
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i) instanceof UserMessage) {
                return i;
            }
        }
        return -1;
    }

    private final Object memoryId;
    private final UnaryOperator<ModelProfileRef> profileSupplier;
    private final double compactThresholdTokens;
    /** 检查点归档；为 null 时不归档（仅测试/兜底）。 */
    private final MemoryCheckpointStore checkpointStore;
    private final CompactionListener listener;
    private final AtomicBoolean compacting = new AtomicBoolean(false);
    private final AtomicReference<List<ChatMessage>> messages =
            new AtomicReference<>(new ArrayList<>());
    /** 冷却期截止时间（摘要/归档失败后置位）。 */
    private volatile long noCompactBeforeAt = 0L;
    /** 缺 id 工具调用的合成 id 序列（call_mem_N），AtomicInteger 防并发 add 撞号。 */
    private final java.util.concurrent.atomic.AtomicInteger idSeq = new java.util.concurrent.atomic.AtomicInteger();
    /** 当前生效的压缩总时限（默认 {@link #SUMMARY_TIMEOUT_MS}，单测可调）。 */
    volatile long summaryTimeoutMs = SUMMARY_TIMEOUT_MS;
    private volatile dev.langchain4j.store.memory.chat.ChatMemoryStore store;

    /** 摘要模型引用：档案 + 模型构建函数（压缩执行时才解析，档案热更即生效）。 */
    public record ModelProfileRef(top.dddpeter.himate.model.ModelProfile profile,
                                  java.util.function.Function<top.dddpeter.himate.model.ModelProfile,
                                          dev.langchain4j.model.chat.ChatModel> modelBuilder) {}

    public AutoCompactingChatMemory(Object memoryId,
                                    UnaryOperator<ModelProfileRef> profileSupplier,
                                    double compactThresholdTokens,
                                    MemoryCheckpointStore checkpointStore,
                                    CompactionListener listener) {
        this.memoryId = memoryId;
        this.profileSupplier = profileSupplier;
        this.compactThresholdTokens = compactThresholdTokens;
        this.checkpointStore = checkpointStore;
        this.listener = listener;
    }

    /** 绑定持久化 store 并恢复历史（构建后调用一次）；恢复时顺带修复存量畸形序列。 */
    public void bindStore(dev.langchain4j.store.memory.chat.ChatMemoryStore store) {
        this.store = store;
        messages.set(new ArrayList<>(store.getMessages(memoryId)));
        sanitize();
    }

    @Override
    public Object id() {
        return memoryId;
    }

    @Override
    public void add(ChatMessage message) {
        List<ChatMessage> next;
        List<ChatMessage> cur;
        List<ChatMessage> trimmedAway = null;
        // CAS 重试：与压缩写回共用 AtomicReference，避免谁后 set 谁覆盖另一端的结果
        do {
            cur = messages.get();
            // 缺 id 的工具调用/结果就地归一化：源头消除脏数据，压缩配对（按 id）才能正常工作
            ChatMessage normalized = normalizeToolIds(message, cur);
            if (normalized instanceof SystemMessage) {
                // 框架语义：system 唯一且在首位，重复 add 视为替换
                next = new ArrayList<>(cur.size() + 1);
                next.add(normalized);
                for (ChatMessage m : cur) {
                    if (!(m instanceof SystemMessage)) {
                        next.add(m);
                    }
                }
            } else {
                next = new ArrayList<>(cur);
                next.add(normalized);
            }
            trimmedAway = null;
            if (next.size() > HARD_MAX_MESSAGES) {
                HardTrimResult ht = hardTrim(next);
                next = ht.remaining();
                trimmedAway = ht.dropped();
            }
        } while (!messages.compareAndSet(cur, next));
        // 归档在 CAS 成功后执行：并发 add 各自重算裁剪时，只有写入成功的这份归档（重复归档
        // 会让检查点出现同批原文的两份，recallHistory 检索出重复段落）
        if (trimmedAway != null && !trimmedAway.isEmpty()) {
            try {
                archive(trimmedAway, MemoryCheckpointStore.KIND_HARD_TRIM, null);
            } catch (Exception e) {
                log.error("硬裁剪归档失败，以下消息将丢失: id={} count={} error={}",
                        memoryId, trimmedAway.size(), e.getMessage());
            }
        }
        persist();
        compactIfNeeded();
    }

    /**
     * 就地归一化缺失的 tool_call / tool 结果 id（流式上游偶发不带 id，回传严格网关会被
     * 「messages 参数非法」类错误拒绝）：AiMessage 的请求补合成 id；结果消息认领尾部最近
     * 一组未消费的请求 id。认领不到时保持 null，由出站净化器按孤儿结果处理。
     */
    private ChatMessage normalizeToolIds(ChatMessage message, List<ChatMessage> current) {
        if (message instanceof AiMessage ai && ai.hasToolExecutionRequests()) {
            boolean hasBlank = ai.toolExecutionRequests().stream().anyMatch(r -> isBlank(r.id()));
            if (!hasBlank) {
                return ai;
            }
            List<dev.langchain4j.agent.tool.ToolExecutionRequest> rebuilt = new ArrayList<>(ai.toolExecutionRequests());
            for (int i = 0; i < rebuilt.size(); i++) {
                dev.langchain4j.agent.tool.ToolExecutionRequest r = rebuilt.get(i);
                if (isBlank(r.id())) {
                    rebuilt.set(i, r.toBuilder().id("call_mem_" + idSeq.incrementAndGet()).build());
                }
            }
            return ai.toBuilder().toolExecutionRequests(rebuilt).build();
        }
        if (message instanceof ToolExecutionResultMessage tr && isBlank(tr.id())) {
            String claim = claimUnfulfilledRequestId(current);
            if (claim != null) {
                return tr.toBuilder().id(claim).build();
            }
        }
        return message;
    }

    /** 从尾部向前找最近一组 AiMessage tool_calls，返回其中第一个还没有结果认领的请求 id。 */
    private static String claimUnfulfilledRequestId(List<ChatMessage> list) {
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i) instanceof AiMessage ai && ai.hasToolExecutionRequests()) {
                List<String> unfulfilled = new ArrayList<>();
                for (dev.langchain4j.agent.tool.ToolExecutionRequest r : ai.toolExecutionRequests()) {
                    if (!isBlank(r.id())) {
                        unfulfilled.add(r.id());
                    }
                }
                for (int j = i + 1; j < list.size(); j++) {
                    if (list.get(j) instanceof ToolExecutionResultMessage res && !isBlank(res.id())) {
                        unfulfilled.remove(res.id());
                    }
                }
                return unfulfilled.isEmpty() ? null : unfulfilled.get(0);
            }
        }
        return null;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /**
     * 修复存储中已存在的畸形消息序列（工具链中途失败残留、缺 id 等），见
     * {@link MessageSanitizer}。在会话恢复与 LLM 调用失败后调用；没有畸形时零成本返回。
     *
     * @return 是否发生了修复写回
     */
    public boolean sanitize() {
        List<ChatMessage> cur;
        List<ChatMessage> next;
        do {
            cur = messages.get();
            MessageSanitizer.Result result = MessageSanitizer.sanitize(cur);
            if (!result.changed()) {
                return false;
            }
            next = new ArrayList<>(result.messages());
        } while (!messages.compareAndSet(cur, next));
        persist();
        log.info("会话记忆已修复畸形消息序列: id={} {} 条", memoryId, next.size());
        return true;
    }

    @Override
    public List<ChatMessage> messages() {
        return messages.get();
    }

    /** 当前窗口的估算 token（顶栏上下文占用展示用）。 */
    public int estimatedTokens() {
        return estimateTokens(messages.get());
    }

    @Override
    public void clear() {
        messages.set(new ArrayList<>());
        persist();
    }

    /** 硬裁窗结果：裁后保留列表 + 被裁掉待归档的消息。 */
    private record HardTrimResult(List<ChatMessage> remaining, List<ChatMessage> dropped) {}

    /** 硬裁窗：保 system + 最新 N 条；边界同样避开孤儿 tool result。被裁掉的消息由调用方在 CAS 成功后归档。 */
    private HardTrimResult hardTrim(List<ChatMessage> list) {
        boolean hasSystem = list.get(0) instanceof SystemMessage;
        int from = hasSystem ? 1 : 0;
        int start = recentStart(list, HARD_MAX_MESSAGES - (hasSystem ? 1 : 0), from);
        List<ChatMessage> trimmed = new ArrayList<>();
        if (hasSystem) {
            trimmed.add(list.get(0));
        }
        trimmed.addAll(list.subList(start, list.size()));
        return new HardTrimResult(trimmed, new ArrayList<>(list.subList(from, start)));
    }

    private void persist() {
        dev.langchain4j.store.memory.chat.ChatMemoryStore s = store;
        if (s != null) {
            s.updateMessages(memoryId, messages.get());
        }
    }

    /**
     * 估算 token 超阈值 → 同步压缩；条数下限只挡"摘要区无内容"的情况
     * （size ≤ KEEP_RECENT+system 时 doCompact 自己也会退出）。
     */
    /** 摘要区最小 token 下限：低于此值不值得一次 LLM 摘要调用（当前回合强制保留后的防抖）。 */
    static final int MIN_SUMMARY_REGION_TOKENS = 500;

    private void compactIfNeeded() {
        List<ChatMessage> current = messages.get();
        if (estimateTokens(current) < compactThresholdTokens || current.size() <= KEEP_RECENT / 2) {
            return;
        }
        if (System.currentTimeMillis() < noCompactBeforeAt || !compacting.compareAndSet(false, true)) {
            return;
        }
        try {
            doCompact(current);
        } catch (Exception e) {
            noCompactBeforeAt = System.currentTimeMillis() + COMPACT_FAILURE_BACKOFF_MS;
            log.warn("记忆压缩失败（保留原窗口，{} 秒后重试）: id={} error={}",
                    COMPACT_FAILURE_BACKOFF_MS / 1000, memoryId, e.getMessage());
            notify(new CompactionEvent("compaction_failed", current.size(), estimateTokens(current), 0, 0, 0));
        } finally {
            compacting.set(false);
        }
    }

    /** 压缩执行：摘要 → 归档检查点 → 写回。写回基于最新列表，压缩期间新增的消息落入保留区不丢。 */
    private void doCompact(List<ChatMessage> current) {
        boolean hasSystem = !current.isEmpty() && current.get(0) instanceof SystemMessage;
        int oldFrom = hasSystem ? 1 : 0;
        int keepFrom = recentStart(current, KEEP_RECENT, oldFrom);
        // 当前回合强制保留：最后一条 UserMessage 起的全部消息不进摘要区——
        // 工具循环中间触发的压缩不得把进行中任务的中间成果摘要掉（doom loop 第三根因：
        // 模型发现"刚读的没了"再读一遍，轮数就这么烧光）
        int lastUserIdx = lastUserMessageIndex(current);
        if (lastUserIdx > oldFrom) {
            keepFrom = Math.min(keepFrom, lastUserIdx);
        }
        if (keepFrom <= oldFrom) {
            return;
        }
        int estBefore = estimateTokens(current);
        // 摘要区太小不值得一次 LLM 摘要调用（当前回合强制保留后摘要区可能被压得很薄）：
        // 留着它，等下轮再攒——每次压缩都在消耗摘要区，不会死循环
        int oldRegionTokens = estBefore - estimateTokens(current.subList(oldFrom, keepFrom));
        if (oldRegionTokens < MIN_SUMMARY_REGION_TOKENS) {
            log.debug("摘要区过小，跳过压缩: id={} est={} oldRegion={}tok", memoryId, estBefore, oldRegionTokens);
            return;
        }
        notify(new CompactionEvent("compacting", current.size(), estBefore, 0, 0, 0));

        List<ChatMessage> oldMessages = new ArrayList<>(current.subList(oldFrom, keepFrom));
        String summary = summarize(oldMessages, currentTaskText());
        if (summary == null || summary.isBlank()) {
            log.info("压缩摘要为空/失败，跳过本次压缩: id={}", memoryId);
            throw new IllegalStateException("压缩摘要为空");
        }
        // 归档失败会抛出：宁可不压缩，也不能在没有检查点的情况下丢原文
        int checkpointSeq = archive(oldMessages, MemoryCheckpointStore.KIND_COMPACT, summary);

        List<ChatMessage> latest;
        List<ChatMessage> next;
        // CAS 写回：压缩期间若有 add 先写入，重试基于最新列表拼装，新增消息落入保留区不丢
        do {
            latest = messages.get();
            next = new ArrayList<>();
            if (!latest.isEmpty() && latest.get(0) instanceof SystemMessage) {
                next.add(latest.get(0));
            }
            next.add(new AiMessage(summaryMessage(summary, checkpointSeq)));
            next.addAll(latest.subList(Math.min(keepFrom, latest.size()), latest.size()));
        } while (!messages.compareAndSet(latest, next));
        persist();
        log.info("会话记忆已压缩: id={} {} 条 → {} 条（约 {} → {} token，摘要 {} 字符，检查点 #{}）",
                memoryId, latest.size(), next.size(), estBefore, estimateTokens(next), summary.length(), checkpointSeq);
        notify(new CompactionEvent("compacted", latest.size(), estBefore, next.size(), estimateTokens(next), checkpointSeq));
    }

    private int archive(List<ChatMessage> dropped, String kind, String summary) {
        if (checkpointStore == null || dropped.isEmpty()) {
            return 0;
        }
        return checkpointStore.save(String.valueOf(memoryId), kind, dropped, estimateTokens(dropped), summary);
    }

    private static String summaryMessage(String summary, int checkpointSeq) {
        String head = SUMMARY_HEAD;
        if (checkpointSeq > 0) {
            head += "（原文已归档为检查点 #" + checkpointSeq + "，需要更细的内容时调用 recallHistory 工具检索原文）";
        }
        return head + "：\n" + summary;
    }

    // ==================== 进行中任务注入（PLAN-LONG-TASK） ====================

    /** 进行中任务文本供给器：压缩摘要时才调用（返回当前活跃回合的用户消息）；可空。 */
    private volatile java.util.function.Supplier<String> currentTaskSupplier;

    /** 挂/摘进行中任务供给器（流式链路开工挂上、收尾摘除；供给器内部自行查询活跃回合）。 */
    public void setCurrentTaskSupplier(java.util.function.Supplier<String> supplier) {
        this.currentTaskSupplier = supplier;
    }

    /** 安全取当前任务文本（供给器抛错按无任务处理，不阻断压缩）。 */
    private String currentTaskText() {
        java.util.function.Supplier<String> s = currentTaskSupplier;
        if (s == null) {
            return null;
        }
        try {
            return s.get();
        } catch (Exception e) {
            log.debug("进行中任务供给失败（忽略）: id={} error={}", memoryId, e.getMessage());
            return null;
        }
    }

    private void notify(CompactionEvent event) {
        if (listener == null) {
            return;
        }
        try {
            listener.onCompaction(event);
        } catch (Exception e) {
            log.debug("压缩进度通知失败: id={} error={}", memoryId, e.getMessage());
        }
    }

    /** 旧消息 → transcript → 模型摘要；超预算分块，任何一块失败则整体返回 null。currentTask 非空时注入摘要输入（保证摘要带上进行中任务）。 */
    private String summarize(List<ChatMessage> oldMessages, String currentTask) {
        List<List<ChatMessage>> chunks = splitChunks(oldMessages);
        if (chunks.isEmpty()) {
            return null;
        }

        ModelProfileRef ref = profileSupplier.apply(null);
        if (ref == null || ref.profile() == null) {
            log.debug("无可用摘要档案，跳过压缩: id={}", memoryId);
            return null;
        }
        ChatModel model;
        try {
            model = ref.modelBuilder().apply(ref.profile());
        } catch (Exception e) {
            log.warn("压缩摘要模型构建失败: id={} error={}", memoryId, e.getMessage());
            return null;
        }

        // 块太多时：首块（含上一轮摘要，是最早内容的浓缩）+ 最近的若干块；中间的块只归档不进摘要
        int total = chunks.size();
        int tailFrom = Math.max(1, total - (MAX_SUMMARY_CHUNKS - 1));
        long deadline = System.currentTimeMillis() + summaryTimeoutMs;
        StringBuilder merged = new StringBuilder();
        int summarized = 0;
        for (int i = 0; i < total; i++) {
            if (i != 0 && i < tailFrom) {
                continue;
            }
            // 进行中任务注入首块输入：压缩发生时用户正在做的任务，模型必须保留其目标与进展
            // （DB 实锤：压缩摘要只写了上一任务的背景，当前评审任务只字未提 → 模型失忆从头再来）
            String part = summarizeChunk(model, chunks.get(i), deadline, i == 0 ? currentTask : null);
            if (part == null) {
                return null;
            }
            summarized++;
            if (total > 1) {
                merged.append("〔第 ").append(summarized).append(" 段〕");
            }
            merged.append(part).append('\n');
        }
        int skipped = total - summarized;
        if (skipped > 0) {
            merged.append("（另有 ").append(skipped).append(" 段较早的对话未纳入摘要，原文在检查点里，可用 recallHistory 检索）\n");
        }
        return merged.toString().trim();
    }

    /** 一块摘要；超出 {@code deadline} 没回就放弃这一块（整次压缩随之失败）。currentTask 非空时置顶注入该块输入。 */
    private String summarizeChunk(ChatModel model, List<ChatMessage> chunk, long deadline, String currentTask) {
        long remaining = deadline - System.currentTimeMillis();
        if (remaining <= 0) {
            log.warn("压缩摘要超时（总时限 {} ms 用完）: id={}", summaryTimeoutMs, memoryId);
            return null;
        }
        String transcript = transcript(chunk);
        if (currentTask != null && !currentTask.isBlank()) {
            transcript = "【进行中的任务（压缩发生时用户正在进行，摘要务必保留其目标与已知进展）】"
                    + currentTask.strip() + "\n\n" + transcript;
        }
        String prompt = SUMMARY_PROMPT.formatted(transcript);
        java.util.concurrent.CompletableFuture<String> call;
        try {
            call = java.util.concurrent.CompletableFuture.supplyAsync(() -> model.chat(prompt), SUMMARY_EXECUTOR);
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            // 线程池有界且已饱和：按本次摘要失败处理（保留原窗口，退避后重试）
            log.warn("压缩摘要线程池已饱和，跳过本次压缩: id={}", memoryId);
            return null;
        }
        try {
            String out = call.get(remaining, java.util.concurrent.TimeUnit.MILLISECONDS);
            return out == null ? null : out.trim();
        } catch (java.util.concurrent.TimeoutException e) {
            call.cancel(true);   // 尽力打断还在跑的调用；打不断也只是后台多跑一会儿
            log.warn("压缩摘要调用超时（{} ms）: id={}", remaining, memoryId);
            return null;
        } catch (Exception e) {
            log.warn("压缩摘要调用失败: id={} error={}", memoryId, e.getMessage());
            return null;
        }
    }

    /** 按预算把待摘要消息切成连续的块（单条不会超预算：transcriptLine 已带单条上限）。 */
    static List<List<ChatMessage>> splitChunks(List<ChatMessage> messages) {
        List<List<ChatMessage>> chunks = new ArrayList<>();
        List<ChatMessage> current = new ArrayList<>();
        int used = 0;
        for (ChatMessage m : messages) {
            int len = ChatMessageText.transcriptLine(m).length() + 1;
            if (!current.isEmpty() && used + len > SUMMARY_INPUT_CHARS) {
                chunks.add(current);
                current = new ArrayList<>();
                used = 0;
            }
            current.add(m);
            used += len;
        }
        if (!current.isEmpty()) {
            chunks.add(current);
        }
        return chunks;
    }

    private static String transcript(List<ChatMessage> chunk) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : chunk) {
            sb.append(ChatMessageText.transcriptLine(m)).append('\n');
        }
        return sb.toString();
    }

    static int estimateTokens(List<ChatMessage> msgs) {
        int total = 0;
        for (ChatMessage m : msgs) {
            total += PER_MESSAGE_OVERHEAD + ChatMessageText.textLength(m) / CHARS_PER_TOKEN;
        }
        return total;
    }
}
