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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

/**
 * 自动压缩会话记忆：按顺序保留全部消息，估算 token 超阈值时把旧轮次异步摘要成
 * 一条 AiMessage 塞回头部，尾部保留最近 KEEP_RECENT 条原文。
 *
 * <p>对比 MessageWindowChatMemory 的按条数硬丢（失忆），本实现丢内容前先浓缩；
 * 长期事实仍由 userMemoryTools 链路写 ~/.himate/MEMORY.md，两者互补。
 *
 * <p>并发语义：压缩每会话单飞（AtomicBoolean 去重）；压缩期间新增的消息写回时
 * 重算边界，落在保留窗口内不会丢失；摘要失败静默跳过（下轮 add 再触发）。
 * 工具调用序列（AiMessage+toolRequests → ToolExecutionResultMessage）不跨压缩边界切开。
 */
public class AutoCompactingChatMemory implements ChatMemory {

    private static final Logger log = LoggerFactory.getLogger(AutoCompactingChatMemory.class);

    /** 兜底硬上限（条数，含 system）：压缩滞后时的最后防线。 */
    static final int HARD_MAX_MESSAGES = 200;
    /** 压缩后保留的最近原文条数（不参与摘要）。 */
    static final int KEEP_RECENT = 8;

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

    /** token 估算常数：每 4 字符 ≈ 1 token + 每条固定开销（中文略低估，保守触发）。 */
    static final int CHARS_PER_TOKEN = 4;
    static final int PER_MESSAGE_OVERHEAD = 8;
    /** 摘要输入字符预算（超出从最旧侧丢弃，防摘要请求自身爆窗）。 */
    static final int SUMMARY_INPUT_CHARS = 60_000;

    private final Object memoryId;
    private final UnaryOperator<ModelProfileRef> profileSupplier;
    private final double compactThresholdTokens;
    private final CompactExecutor compactExecutor;
    private final AtomicBoolean compacting = new AtomicBoolean(false);
    private final AtomicReference<List<ChatMessage>> messages =
            new AtomicReference<>(new ArrayList<>());
    private volatile dev.langchain4j.store.memory.chat.ChatMemoryStore store;

    /** 摘要模型引用：档案 + 模型构建函数（压缩执行时才解析，档案热更即生效）。 */
    public record ModelProfileRef(top.dddpeter.himate.model.ModelProfile profile,
                                  java.util.function.Function<top.dddpeter.himate.model.ModelProfile,
                                          dev.langchain4j.model.chat.ChatModel> modelBuilder) {}

    /** 压缩执行通道：提交异步任务（由注册表提供线程池）。 */
    public interface CompactExecutor {
        void submit(Runnable task);
    }

    public AutoCompactingChatMemory(Object memoryId,
                                    UnaryOperator<ModelProfileRef> profileSupplier,
                                    double compactThresholdTokens,
                                    CompactExecutor compactExecutor) {
        this.memoryId = memoryId;
        this.profileSupplier = profileSupplier;
        this.compactThresholdTokens = compactThresholdTokens;
        this.compactExecutor = compactExecutor;
    }

    /** 绑定持久化 store 并恢复历史（构建后调用一次）。 */
    public void bindStore(dev.langchain4j.store.memory.chat.ChatMemoryStore store) {
        this.store = store;
        messages.set(new ArrayList<>(store.getMessages(memoryId)));
    }

    @Override
    public Object id() {
        return memoryId;
    }

    @Override
    public void add(ChatMessage message) {
        List<ChatMessage> next;
        if (message instanceof SystemMessage) {
            // 框架语义：system 唯一且在首位，重复 add 视为替换
            List<ChatMessage> cur = messages.get();
            next = new ArrayList<>(cur.size() + 1);
            next.add(message);
            for (ChatMessage m : cur) {
                if (!(m instanceof SystemMessage)) {
                    next.add(m);
                }
            }
        } else {
            next = new ArrayList<>(messages.get());
            next.add(message);
        }
        if (next.size() > HARD_MAX_MESSAGES) {
            next = hardTrim(next);
        }
        messages.set(next);
        persist();
        maybeCompact();
    }

    @Override
    public List<ChatMessage> messages() {
        return messages.get();
    }

    @Override
    public void clear() {
        messages.set(new ArrayList<>());
        persist();
    }

    /** 硬裁窗：保 system + 最新 N 条；边界同样避开孤儿 tool result。 */
    private static List<ChatMessage> hardTrim(List<ChatMessage> list) {
        boolean hasSystem = list.get(0) instanceof SystemMessage;
        int from = recentStart(list, HARD_MAX_MESSAGES - (hasSystem ? 1 : 0), hasSystem ? 1 : 0);
        List<ChatMessage> trimmed = new ArrayList<>();
        if (hasSystem) {
            trimmed.add(list.get(0));
        }
        trimmed.addAll(list.subList(from, list.size()));
        return trimmed;
    }

    private void persist() {
        dev.langchain4j.store.memory.chat.ChatMemoryStore s = store;
        if (s != null) {
            s.updateMessages(memoryId, messages.get());
        }
    }

    /** 估算 token 超阈值 → 异步压缩（单飞）；条数下限防过早压缩（system+摘要+保留区最少 10 条才有压缩价值）。 */
    private void maybeCompact() {
        List<ChatMessage> current = messages.get();
        // 仅 token 阈值触发；条数下限只挡"摘要区无内容"的情况（size ≤ KEEP_RECENT+system 时 doCompact 自己也会退出）
        if (estimateTokens(current) < compactThresholdTokens || current.size() <= KEEP_RECENT / 2) {
            return;
        }
        if (!compacting.compareAndSet(false, true)) {
            return;
        }
        compactExecutor.submit(() -> {
            try {
                doCompact();
            } catch (Exception e) {
                log.warn("记忆压缩失败（保留原窗口，稍后重试）: id={} error={}", memoryId, e.getMessage());
            } finally {
                compacting.set(false);
            }
        });
    }

    /**
     * 压缩执行（压缩线程上）：写回时基于当前列表重算边界（压缩期间新增的消息
     * 落入保留窗口，不丢）；摘要文本基于提交时的快照内容。
     */
    private void doCompact() {
        List<ChatMessage> current = messages.get();
        boolean hasSystem = !current.isEmpty() && current.get(0) instanceof SystemMessage;
        int oldFrom = hasSystem ? 1 : 0;
        int keepFrom = recentStart(current, KEEP_RECENT, oldFrom);
        if (keepFrom <= oldFrom) {
            return;
        }
        List<ChatMessage> oldMessages = current.subList(oldFrom, keepFrom);
        String summary = summarize(oldMessages);
        if (summary == null || summary.isBlank()) {
            log.info("压缩摘要为空/失败，跳过本次压缩: id={}", memoryId);
            return;
        }

        // 写回：重算（压缩期间可能有新增消息）
        List<ChatMessage> latest = messages.get();
        boolean sys = !latest.isEmpty() && latest.get(0) instanceof SystemMessage;
        int from = sys ? 1 : 0;
        int recentFrom = recentStart(latest, KEEP_RECENT, from);
        if (recentFrom <= from) {
            return;
        }
        List<ChatMessage> next = new ArrayList<>();
        if (sys) {
            next.add(latest.get(0));
        }
        next.add(new AiMessage(
                "【历史对话摘要】以下是本会话较早对话的浓缩（原文已省略，作为背景知识使用）：\n" + summary));
        next.addAll(latest.subList(recentFrom, latest.size()));
        int dropped = recentFrom - from;
        messages.set(next);
        persist();
        log.info("会话记忆已压缩: id={} {} 条 → {} 条（摘要 {} 字符）",
                memoryId, latest.size(), next.size(), summary.length());
        if (dropped > oldMessages.size()) {
            log.warn("压缩期间新增消息较多，部分中间消息未纳入摘要被裁剪: id={} dropped={}", memoryId, dropped);
        }
    }

    /** 旧消息 → transcript → 低温度模型摘要；失败返回 null。 */
    private String summarize(List<ChatMessage> oldMessages) {
        List<String> lines = new ArrayList<>();
        int budget = SUMMARY_INPUT_CHARS;
        for (int i = oldMessages.size() - 1; i >= 0 && budget > 0; i--) {
            String line = render(oldMessages.get(i));
            int len = line.length() + 1;
            if (len > budget) {
                break;
            }
            budget -= len;
            lines.add(line);
        }
        if (lines.isEmpty()) {
            return null;
        }
        StringBuilder transcript = new StringBuilder();
        for (int i = lines.size() - 1; i >= 0; i--) {
            transcript.append(lines.get(i)).append('\n');
        }

        ModelProfileRef ref = profileSupplier.apply(null);
        if (ref == null || ref.profile() == null) {
            log.debug("无可用摘要档案，跳过压缩: id={}", memoryId);
            return null;
        }
        try {
            ChatModel model = ref.modelBuilder().apply(ref.profile());
            String prompt = """
                    请把以下 AI 助手对话记录浓缩为一段简洁摘要，供后续对话作为背景知识使用。
                    要求：
                    - 保留关键事实、决定、用户偏好、未完成的任务与结论
                    - 忽略寒暄与重复内容，按主题分条陈述，总长不超过 600 字
                    - 直接输出摘要正文，不要任何前后缀说明

                    【对话记录】
                    %s""".formatted(transcript.toString());
            String out = model.chat(prompt);
            return out == null ? null : out.trim();
        } catch (Exception e) {
            log.warn("压缩摘要调用失败: id={} error={}", memoryId, e.getMessage());
            return null;
        }
    }

    static String render(ChatMessage m) {
        if (m instanceof SystemMessage sm) {
            return "[system] " + sm.text();
        }
        if (m instanceof UserMessage um) {
            return "[user] " + um.singleText();
        }
        if (m instanceof AiMessage am) {
            return "[assistant] " + am.text();
        }
        return "[" + m.type() + "]";
    }

    static int estimateTokens(List<ChatMessage> msgs) {
        int total = 0;
        for (ChatMessage m : msgs) {
            total += PER_MESSAGE_OVERHEAD + render(m).length() / CHARS_PER_TOKEN;
        }
        return total;
    }
}
