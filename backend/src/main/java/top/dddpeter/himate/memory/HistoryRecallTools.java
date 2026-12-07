package top.dddpeter.himate.memory;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import dev.langchain4j.data.message.ChatMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.dddpeter.himate.tools.StopCheck;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * 暴露给 LLM 的会话历史回溯工具：在上下文压缩时归档的检查点里检索原文。
 *
 * <p>压缩后记忆里只剩几百字的摘要，用户追问早先细节（某条命令的输出、代码片段、某个结论的
 * 依据）时，模型靠本工具回到检查点取原文。会话 ID 由 {@code @ToolMemoryId} 注入（同
 * {@code top.dddpeter.himate.tools.GuardedSearchTool}，流式/同步链路均可靠）。
 * 失败绝不抛异常，返回可读提示。
 */
@Component
public class HistoryRecallTools {

    /** 返回给模型的片段条数与总字符上限：一次回溯不能把刚压缩好的上下文又撑满。 */
    static final int MAX_HITS = 12;
    static final int MAX_OUTPUT_CHARS = 6_000;
    /** 单条命中片段的最大字符数（关键词前后各取一段）。 */
    static final int SNIPPET_CHARS = 600;
    private static final int MAX_KEYWORDS = 8;
    /**
     * 单次检索的扫描上限（字符）：从最新的检查点往前扫，够了就停。
     * 检查点里是全量原文（含工具输出），一个会话攒几十兆很正常，模型又能反复调这个工具。
     */
    static final long MAX_SCAN_CHARS = 2_000_000L;
    /** 当前生效的扫描上限（默认 {@link #MAX_SCAN_CHARS}，单测可调）。 */
    long maxScanChars = MAX_SCAN_CHARS;
    private static final int SUMMARY_PREVIEW_CHARS = 300;
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private static final Logger log = LoggerFactory.getLogger(HistoryRecallTools.class);

    private final MemoryCheckpointStore store;

    public HistoryRecallTools(MemoryCheckpointStore store) {
        this.store = store;
    }

    @Tool("检索本会话更早的原始对话记录（上下文压缩时归档的检查点，含工具调用的完整输出）。"
            + "当【历史对话摘要】只有概括、缺少细节，或用户追问之前聊过的具体内容"
            + "（某条命令的输出、代码片段、文件路径、某个结论的依据）时调用。"
            + "keywords 用最有区分度的词，多个用英文逗号分隔；留空则列出全部检查点及摘要。")
    public String recallHistory(
            @P(value = "检索关键词，逗号分隔；留空则列出检查点", name = "keywords") String keywords,
            @ToolMemoryId Object memoryId) {
        // 停止检查（真停止）：检查点检索可能大文本扫描，入口拦一次
        StopCheck.throwIfStopped(memoryId);
        String sessionId = memoryId == null ? null : memoryId.toString();
        if (sessionId == null
                || !top.dddpeter.himate.db.SessionMetaStore.SAFE_ID.matcher(sessionId).matches()) {
            return "无法确定当前会话，未检索。";
        }
        try {
            List<MemoryCheckpointStore.Checkpoint> checkpoints = store.list(sessionId);
            if (checkpoints.isEmpty()) {
                return "本会话没有归档的检查点（尚未发生过上下文压缩）。";
            }
            List<String> words = parseKeywords(keywords);
            return words.isEmpty() ? listCheckpoints(checkpoints) : search(sessionId, checkpoints, words);
        } catch (Exception e) {
            log.warn("recallHistory 失败: sessionId={} error={}", sessionId, e.getMessage());
            return "检索归档失败：" + e.getMessage();
        }
    }

    /** 逗号/顿号/空白分隔，去重、统一小写，最多 MAX_KEYWORDS 个。 */
    static List<String> parseKeywords(String keywords) {
        LinkedHashSet<String> words = new LinkedHashSet<>();
        if (keywords != null) {
            for (String w : keywords.split("[,，、;；\\s]+")) {
                String word = w.strip().toLowerCase(Locale.ROOT);
                if (!word.isEmpty()) {
                    words.add(word);
                }
                if (words.size() >= MAX_KEYWORDS) {
                    break;
                }
            }
        }
        return new ArrayList<>(words);
    }

    private static String listCheckpoints(List<MemoryCheckpointStore.Checkpoint> checkpoints) {
        StringBuilder sb = new StringBuilder("本会话共有 ").append(checkpoints.size())
                .append(" 个归档检查点（按时间先后）。传关键词可检索其中的原文片段：\n");
        for (MemoryCheckpointStore.Checkpoint cp : checkpoints) {
            sb.append("#").append(cp.seq())
                    .append(" · ").append(TIME.format(Instant.ofEpochMilli(cp.createdAt())))
                    .append(" · ").append(cp.messageCount()).append(" 条消息");
            if (cp.summary() != null && !cp.summary().isBlank()) {
                String summary = cp.summary().strip();
                sb.append(" · 摘要：").append(summary.length() > SUMMARY_PREVIEW_CHARS
                        ? summary.substring(0, SUMMARY_PREVIEW_CHARS) + "…" : summary);
            } else if (MemoryCheckpointStore.KIND_DEGRADE.equals(cp.kind())) {
                sb.append(" · 工具输出归档（上下文整理时移出窗口的原文，完整可检索）");
            } else {
                sb.append(" · 无摘要（超条数上限的硬裁剪）");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** 一条命中：检查点序号、检查点内序号（从 1 起）、角色标签、原文、命中关键词数。 */
    private record Hit(int seq, int index, String label, String text, int score) {}

    private String search(String sessionId, List<MemoryCheckpointStore.Checkpoint> checkpoints,
                          List<String> words) {
        List<Hit> hits = new ArrayList<>();
        int scanned = 0;
        long scannedChars = 0;
        int unsearched = 0;
        // 从最新的检查点往前扫：越近的越可能被追问；达到扫描上限就停
        outer:
        for (int c = checkpoints.size() - 1; c >= 0; c--) {
            MemoryCheckpointStore.Checkpoint cp = checkpoints.get(c);
            List<ChatMessage> msgs = store.messagesOf(sessionId, cp.seq());
            for (int i = 0; i < msgs.size(); i++) {
                long len = ChatMessageText.textLength(msgs.get(i));
                if (scannedChars > 0 && scannedChars + len > maxScanChars) {
                    unsearched = c + 1;   // 当前这个和它之前的都没扫
                    break outer;
                }
                scannedChars += len;
                scanned++;
                String text = ChatMessageText.fullText(msgs.get(i));
                if (text.isBlank()) {
                    continue;
                }
                String lower = text.toLowerCase(Locale.ROOT);
                int score = 0;
                for (String word : words) {
                    if (lower.contains(word)) {
                        score++;
                    }
                }
                if (score > 0) {
                    hits.add(new Hit(cp.seq(), i + 1, ChatMessageText.label(msgs.get(i)), text, score));
                }
            }
        }
        String unsearchedNote = unsearched > 0
                ? "（已达到单次扫描上限，更早的 " + unsearched + " 个检查点未检索）" : "";
        if (hits.isEmpty()) {
            return "在 " + scanned + " 条归档消息里没有找到这些关键词。" + unsearchedNote
                    + "可换更短、更有区分度的词再试；或留空先看检查点摘要。";
        }
        // 命中关键词多的在前；相同时越新越靠前
        hits.sort(Comparator.comparingInt(Hit::score).reversed()
                .thenComparing(Comparator.comparingInt(Hit::seq).thenComparingInt(Hit::index).reversed()));

        // 先按总字符上限装片段，再报实际显示条数
        int budget = MAX_OUTPUT_CHARS;
        int shown = 0;
        StringBuilder body = new StringBuilder();
        for (int k = 0; k < Math.min(hits.size(), MAX_HITS) && budget > 200; k++) {
            Hit hit = hits.get(k);
            String snippet = snippet(hit.text(), words, Math.min(SNIPPET_CHARS, budget));
            body.append("【检查点 #").append(hit.seq()).append(" · 第 ").append(hit.index())
                    .append(" 条 · ").append(hit.label())
                    .append("，命中 ").append(hit.score()).append(" 个关键词】\n")
                    .append(snippet).append('\n');
            budget -= snippet.length() + 60;
            shown++;
        }
        StringBuilder sb = new StringBuilder("归档检查点 ").append(checkpoints.size()).append(" 个，扫描 ")
                .append(scanned).append(" 条消息，命中 ").append(hits.size()).append(" 条");
        sb.append(shown < hits.size() ? "（显示前 " + shown + " 条）：" : "：").append('\n').append(body);
        if (shown < hits.size()) {
            sb.append("（另有 ").append(hits.size() - shown).append(" 条未显示，可换更具体的关键词缩小范围）");
        }
        if (unsearched > 0) {
            sb.append(unsearchedNote);
        }
        return sb.toString();
    }

    /** 取第一个关键词命中位置附近的片段，两端被截断时加省略号。 */
    static String snippet(String text, List<String> words, int max) {
        if (text.length() <= max) {
            return text;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        int at = -1;
        for (String word : words) {
            int pos = lower.indexOf(word);
            if (pos >= 0 && (at < 0 || pos < at)) {
                at = pos;
            }
        }
        int start = Math.max(0, at - max / 3);
        int end = Math.min(text.length(), start + max);
        if (end == text.length()) {
            start = Math.max(0, end - max);
        }
        return (start > 0 ? "…" : "") + text.substring(start, end) + (end < text.length() ? "…" : "");
    }
}
