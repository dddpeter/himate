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
 * 聊天消息 → 纯文本的统一渲染（token 估算、摘要 transcript、检查点检索共用）。
 *
 * <p>工具结果是 agent 会话里体积最大的部分（实测占八成）：任何"按消息算体量"的地方都必须把
 * {@code 工具名 + 全文} 和工具调用参数算进去。只按消息类型记固定开销的话，估算值会比实际低一个
 * 数量级，压缩阈值永远够不着。
 */
public final class ChatMessageText {

    /** 摘要 transcript 的单条上限：预算要摊到更多消息上，不能被一条超大工具输出吃光。 */
    static final int CAP_TOOL_RESULT = 1_500;
    static final int CAP_AI_TEXT = 4_000;
    static final int CAP_TOOL_ARGS = 600;
    static final int CAP_USER = 8_000;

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
     * {@link #fullText} 的字符数，但不拼字符串：每条消息 add 都要估算 token，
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
     * CJK 感知的 token 估算：汉字/假名/谚文/全角按 ~1 token/字（GLM 实际 ~0.6-0.7，方向保守
     * 高估），其余按 4 字符 1 token。旧算法（纯 length/4）对中文偏乐观 ~2.5 倍——0.6×contextWindow
     * 的阈值换算成真实 token ≈ 150K+，在 128K 窗口爆掉之前根本够不着（2026-12-06 事故实证：
     * 真实 126K 全程无压缩，下一回合 127K 进场即触发硬裁死亡螺旋）。
     *
     * <p>逐字符遍历（不拼字符串，同 {@link #textLength} 的理由）：窗口 ~40 万字符的遍历在
     * 每轮一次的 add 里只是毫秒级开销。纯 ASCII 文本的估算与旧算法完全一致。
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
        for (int i = 0; i < s.length(); ) {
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
