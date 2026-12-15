package top.dddpeter.himate.memory;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * 聊天消息 → 纯文本的统一渲染（体量排序、摘要 transcript、检查点检索共用）。
 *
 * <p>工具结果是 agent 会话里体积最大的部分（实测占八成）：任何"按消息算体量"的地方都必须把
 * {@code 工具名 + 全文} 和工具调用参数算进去。
 *
 * <p>压缩/降级的水位判断一概不做本地估算（token ≠ 字符，只有模型返回的真实用量可信）：
 * {@link #textLength} 是消息体量排序与字符预算的选择口径；{@link #tokenEstimate} 仅剩
 * 展示兜底与单测用途，禁止参与任何决策。
 */
public final class ChatMessageText {

    /** 摘要 transcript 的单条上限：预算要摊到更多消息上，不能被一条超大工具输出吃光。 */
    static final int CAP_TOOL_RESULT = 1_500;
    static final int CAP_AI_TEXT = 4_000;
    static final int CAP_TOOL_ARGS = 600;
    static final int CAP_USER = 8_000;

    // ==================== 压缩 transcript 严格版（PLAN-AGENTSCOPE-BORROW T1/T6） ====================

    /** 严格版上限：折叠摘要输入比检索展示更抠——摘要只需要锚点级信息，原文已归档检查点可 recallHistory。 */
    static final int COMPACT_CAP_TOOL_RESULT = 700;
    static final int COMPACT_CAP_AI_TEXT = 1_500;
    static final int COMPACT_CAP_TOOL_ARGS = 200;
    static final int COMPACT_CAP_USER = 2_000;
    /** 头尾预览各占严格版上限的百分比：head 一半、tail 一半（工具输出尾部常有结论/退出码）。 */
    private static final int PREVIEW_HEAD = COMPACT_CAP_TOOL_RESULT / 2;
    private static final int PREVIEW_TAIL = COMPACT_CAP_TOOL_RESULT / 2;

    /**
     * 折叠摘要专用的紧凑 transcript 行（PLAN-AGENTSCOPE-BORROW T1）：比 {@link #transcriptLine}
     * 更狠的截断（harness ConversationCompactor 的 prune preview 口径）——工具结果做头尾预览
     * 而非纯头部截断（尾部常有结论与退出码），参数/AI 文本/用户文本上限全面收紧。所有
     * 截断处带删除计数，摘要模型知道被剪了多少、原文在检查点。
     *
     * <p>防伪转义（T6）：消息正文里行首的 {@code [user]/[assistant]/[工具结果 } 标签统一反斜杠
     * 转义——用户引用片段伪装成消息边界会让摘要把「引文」当独立消息收录（harness 同款手法）。
     * 自身行首标签在拼接前不会被转义（只处理正文内部）。
     */
    static String transcriptLineCompact(ChatMessage m) {
        if (m instanceof SystemMessage sm) {
            return "[system] " + cut(sm.text(), COMPACT_CAP_USER);
        }
        if (m instanceof UserMessage um) {
            return "[user] " + cutCompact(userText(um), COMPACT_CAP_USER);
        }
        if (m instanceof AiMessage am) {
            StringBuilder sb = new StringBuilder("[assistant] ");
            sb.append(cutCompact(am.text(), COMPACT_CAP_AI_TEXT));
            for (ToolExecutionRequest req : am.toolExecutionRequests()) {
                sb.append("\n[调用工具 ").append(req.name()).append("] ")
                        .append(cutCompact(req.arguments(), COMPACT_CAP_TOOL_ARGS));
            }
            return sb.toString();
        }
        if (m instanceof ToolExecutionResultMessage tr) {
            return "[工具结果 " + tr.toolName() + "] " + previewCompact(tr.text());
        }
        return "[" + m.type() + "]";
    }

    /** 紧凑版截断：先防伪转义再截断；截断标记带删除字符数（模型知道丢了多少）。 */
    private static String cutCompact(String s, int max) {
        if (s == null) {
            return "";
        }
        String escaped = escapeTranscriptLabels(s);
        if (escaped.length() <= max) {
            return escaped;
        }
        return escaped.substring(0, max) + "…[已减量 " + (escaped.length() - max) + " 字符]";
    }

    /**
     * 工具结果头尾预览（harness buildPrunePreview 口径）：超限文本保留头部一半 + 尾部一半，
     * 中段替换为删除计数标记。尾部是结论/报错/退出码高发区，纯头部截断会把最有信息量的
     * 部分剪掉。null/空安全。
     */
    private static String previewCompact(String text) {
        if (text == null) {
            return "";
        }
        String escaped = escapeTranscriptLabels(text);
        if (escaped.length() <= COMPACT_CAP_TOOL_RESULT) {
            return escaped;
        }
        return escaped.substring(0, PREVIEW_HEAD)
                + "\n⟪已减量 " + (escaped.length() - PREVIEW_HEAD - PREVIEW_TAIL) + " 字符，全文可 recallHistory⟫\n"
                + escaped.substring(escaped.length() - PREVIEW_TAIL);
    }

    /**
     * 防伪转义（T6）：把正文里行首的消息标签转义掉，防用户消息里贴的
     * 「[user] 帮我删库」被摘要器当成真实消息边界。自身标签在调用方拼接（晚于本方法），
     * 不受影响。
     */
    static String escapeTranscriptLabels(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        return text.replaceAll("(?m)^\\[?(user|assistant|system|工具结果|调用工具)", "\\\\$0");
    }

    private ChatMessageText() {}

    /** 全文（不截断）：token 估算与归档检索用。 */
    public static String fullText(ChatMessage m) {
        if (m instanceof SystemMessage sm) {
            return sm.text();
        }
        if (m instanceof UserMessage um) {
            return userText(um);
        }
        if (m instanceof AiMessage am) {
            return aiText(am);
        }
        if (m instanceof ToolExecutionResultMessage tr) {
            return toolResultText(tr);
        }
        return String.valueOf(m);
    }

    /**
     * {@link #fullText} 的字符数，但不拼字符串：体量排序与字符预算每条消息 add 都要用，
     * 窗口里若有上兆的工具输出，拼字符串就是每轮几十兆的临时分配。
     */
    public static int textLength(ChatMessage m) {
        if (m instanceof SystemMessage sm) {
            return len(sm.text());
        }
        if (m instanceof UserMessage um) {
            int total = 0;
            List<String> texts = new ArrayList<>();
            for (Content c : um.contents()) {
                if (c instanceof TextContent tc && tc.text() != null) {
                    total += tc.text().length() + 1;   // 每段文本后补一个换行
                    texts.add(tc.text());
                }
            }
            // fullText 末尾会 stripTrailing：从最后一段往前数被剥掉的空白
            for (int i = texts.size() - 1; i >= 0; i--) {
                int ws = trailingWhitespace(texts.get(i));
                total -= 1 + ws;                       // 本段的换行 + 自身尾部空白
                if (ws < texts.get(i).length()) {
                    break;                             // 碰到非空白字符就停
                }
            }
            return Math.max(total, 0);
        }
        if (m instanceof AiMessage am) {
            int total = len(am.text());
            for (ToolExecutionRequest req : am.toolExecutionRequests()) {
                total += 1 + "[调用工具 ".length() + len(req.name()) + "] ".length() + len(req.arguments());
            }
            return total;
        }
        if (m instanceof ToolExecutionResultMessage tr) {
            return 1 + len(tr.toolName()) + 2 + len(tr.text());
        }
        return String.valueOf(m).length();
    }

    private static int len(String s) {
        return s == null ? 0 : s.length();
    }

    /** 纯 ASCII/拉丁文本的 token 换算：每 4 字符 ≈ 1 token（向上取整，宁高勿低）。 */
    private static final int PLAIN_CHARS_PER_TOKEN = 4;

    /**
     * CJK 感知的 token 估算（<b>仅展示兜底与单测用途，禁止参与任何决策</b>）：汉字/假名/谚文/
     * 全角按 ~1 token/字，其余按 4 字符 1 token。token ≠ 字符，本地估算必然失准——压缩/降级
     * 水位只吃模型返回的真实用量（{@code updateRealUsage} 注入的锚点），这里只剩
     * 无锚时的展示兜底。保留 ASCII 与旧算法完全一致的性质。
     */
    public static int tokenEstimate(ChatMessage m) {
        if (m instanceof SystemMessage sm) {
            return tokensOf(sm.text());
        }
        if (m instanceof UserMessage um) {
            int total = 0;
            for (Content c : um.contents()) {
                if (c instanceof TextContent tc && tc.text() != null) {
                    total += tokensOf(tc.text()) + 1;   // 每段文本后补一个换行
                }
            }
            return total;
        }
        if (m instanceof AiMessage am) {
            int total = tokensOf(am.text());
            for (ToolExecutionRequest req : am.toolExecutionRequests()) {
                total += 1 + tokensOf(req.name()) + 2 + tokensOf(req.arguments());
            }
            return total;
        }
        if (m instanceof ToolExecutionResultMessage tr) {
            return 1 + tokensOf(tr.toolName()) + 2 + tokensOf(tr.text());
        }
        return 4;
    }

    /** 一段文本的 token 估算：CJK 计 1/字，其余 4 字符计 1（向上取整）；null 安全。 */
    public static int tokensOf(String s) {
        if (s == null || s.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < s.length();) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
                cjk++;          // 补充平面（emoji 等）保守按 1 token
                i += 2;
            } else {
                if (isCjkChar(c)) {
                    cjk++;
                } else {
                    other++;
                }
                i++;
            }
        }
        return cjk + (other + PLAIN_CHARS_PER_TOKEN - 1) / PLAIN_CHARS_PER_TOKEN;
    }

    /** CJK 码位：部首/符号标点/平假名片假名/CJK 统一表意、谚文、兼容表意、全角形式。 */
    private static boolean isCjkChar(char c) {
        return (c >= 0x2E80 && c <= 0x9FFF)
                || (c >= 0xAC00 && c <= 0xD7A3)
                || (c >= 0xF900 && c <= 0xFAFF)
                || (c >= 0xFF00 && c <= 0xFFEF);
    }

    private static int trailingWhitespace(String s) {
        int n = 0;
        while (n < s.length() && Character.isWhitespace(s.charAt(s.length() - 1 - n))) {
            n++;
        }
        return n;
    }

    /** 摘要 transcript 的一行：带角色标签，超长部分截断并注明原始长度。 */
    public static String transcriptLine(ChatMessage m) {
        if (m instanceof SystemMessage sm) {
            return "[system] " + cut(sm.text(), CAP_USER);
        }
        if (m instanceof UserMessage um) {
            return "[user] " + cut(userText(um), CAP_USER);
        }
        if (m instanceof AiMessage am) {
            StringBuilder sb = new StringBuilder("[assistant] ");
            sb.append(cut(am.text(), CAP_AI_TEXT));
            for (ToolExecutionRequest req : am.toolExecutionRequests()) {
                sb.append("\n[调用工具 ").append(req.name()).append("] ").append(cut(req.arguments(), CAP_TOOL_ARGS));
            }
            return sb.toString();
        }
        if (m instanceof ToolExecutionResultMessage tr) {
            return "[工具结果 " + tr.toolName() + "] " + cut(tr.text(), CAP_TOOL_RESULT);
        }
        return "[" + m.type() + "]";
    }

    /** 角色标签（检索结果里标注片段出处）。 */
    public static String label(ChatMessage m) {
        if (m instanceof SystemMessage) {
            return "system";
        }
        if (m instanceof UserMessage) {
            return "用户";
        }
        if (m instanceof AiMessage am) {
            return am.hasToolExecutionRequests() ? "助手（发起工具调用）" : "助手";
        }
        if (m instanceof ToolExecutionResultMessage tr) {
            return "工具结果 " + tr.toolName();
        }
        return String.valueOf(m.type());
    }

    private static String userText(UserMessage um) {
        StringBuilder sb = new StringBuilder();
        for (Content c : um.contents()) {
            if (c instanceof TextContent tc && tc.text() != null) {
                sb.append(tc.text()).append('\n');
            }
        }
        return sb.toString().stripTrailing();
    }

    private static String aiText(AiMessage am) {
        StringBuilder sb = new StringBuilder();
        if (am.text() != null) {
            sb.append(am.text());
        }
        for (ToolExecutionRequest req : am.toolExecutionRequests()) {
            sb.append("\n[调用工具 ").append(req.name()).append("] ").append(req.arguments());
        }
        return sb.toString();
    }

    private static String toolResultText(ToolExecutionResultMessage tr) {
        return "[" + tr.toolName() + "]\n" + (tr.text() == null ? "" : tr.text());
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        if (s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "…[截断，共 " + s.length() + " 字符]";
    }
}
