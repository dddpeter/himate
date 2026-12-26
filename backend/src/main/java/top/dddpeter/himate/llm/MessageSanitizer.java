package top.dddpeter.himate.llm;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.model.chat.request.ChatRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 出站消息序列净化器：在消息列表发往模型前修复会被严格网关（智谱 1214「messages 参数非法」等）
 * 拒绝的畸形序列。纯函数、幂等——同一输入重复净化结果不变。
 *
 * <p>修复规则（对应真实触发源）：
 * <ul>
 *   <li>tool_call 缺 id（流式上游偶发）→ 按序补合成 id {@code call_fix_N}；</li>
 *   <li>tool 结果缺 id → 按顺序认领最靠前的未消费请求 id；</li>
 *   <li>无主 tool 结果（前面没有对应 tool_calls）→ 丢弃；</li>
 *   <li>tool_calls 无回应（中途失败/中断残留）→ 补"调用被中断"合成结果，会话不再因此变砖；</li>
 *   <li>空白文本 → 占位文案；既无文本又无工具调用的空消息 → 丢弃。</li>
 * </ul>
 *
 * <p>同类错误的识别与最小序列降级也放在此处，供 {@link SelfHealingChatModel} /
 * {@link SelfHealingStreamingChatModel} 复用。
 */
public final class MessageSanitizer {

    private static final Logger log = LoggerFactory.getLogger(MessageSanitizer.class);

    /** 无回应 tool_calls 补进的结果文案（与记忆侧表述一致）。 */
    public static final String INTERRUPTED_RESULT_TEXT = "（工具调用被中断，未返回结果）";
    /** 空 tool 结果文本占位。 */
    public static final String EMPTY_TOOL_RESULT_TEXT = "（工具返回空结果）";
    /** 空用户消息文本占位。 */
    public static final String EMPTY_USER_TEXT = "（空消息）";

    /** 修复类型计数。 */
    public enum FixType {
        FILLED_NULL_REQUEST_ID, FILLED_NULL_RESULT_ID, DROPPED_ORPHAN_RESULT,
        SYNTHESIZED_INTERRUPTED_RESULT, REPLACED_BLANK_TEXT, DROPPED_EMPTY_MESSAGE,
        SYNTHESIZED_USER_MESSAGE
    }

    /** 净化结果：修复后的列表 + 各修复类型计数（{@link #changed()} 为 false 表示原本就合法）。 */
    public record Result(List<ChatMessage> messages, Map<FixType, Integer> fixes) {
        public boolean changed() {
            return fixes.values().stream().mapToInt(Integer::intValue).sum() > 0;
        }
    }

    private MessageSanitizer() {}

    /** 请求出站前净化：消息列表修复后重建 {@link ChatRequest}（参数原样保留）。 */
    public static ChatRequest withSanitizedMessages(ChatRequest request) {
        Result result = sanitize(request.messages());
        if (!result.changed()) {
            return request;
        }
        log.warn("出站消息序列已净化: {} → {} 条, fixes={}",
                request.messages().size(), result.messages().size(), result.fixes());
        return request.toBuilder().messages(result.messages()).build();
    }

    /** 出站净化（默认允许合成兜底 user）。 */
    public static Result sanitize(List<ChatMessage> input) {
        return sanitize(input, true);
    }

    /**
     * @param synthesizeUser 是否允许合成兜底 user（「继续。」）：出站链路必须开启（严格提供方
     *                       要求序列含 user）；记忆持久化路径必须传 false——幽灵 user 一旦随
     *                       sanitize 写回记忆会固化进窗口，每轮诱导模型擅自续跑。
     */
    public static Result sanitize(List<ChatMessage> input, boolean synthesizeUser) {
        List<ChatMessage> out = new ArrayList<>(input.size());
        // 尚未收到结果的 tool_calls（id 已补齐），顺序即应答顺序
        Deque<ToolExecutionRequest> pending = new ArrayDeque<>();
        Map<FixType, Integer> fixes = new EnumMap<>(FixType.class);
        int synthSeq = 0;

        for (ChatMessage m : input) {
            if (m instanceof ToolExecutionResultMessage tr) {
                String id = tr.id();
                ToolExecutionRequest matched = null;
                if (hasText(id)) {
                    for (ToolExecutionRequest r : pending) {
                        if (id.equals(r.id())) {
                            matched = r;
                            break;
                        }
                    }
                    if (matched != null) {
                        pending.remove(matched);
                    }
                } else if (!pending.isEmpty()) {
                    // 缺 id 的结果按顺序认领最靠前的未消费请求
                    matched = pending.pollFirst();
                }
                if (matched == null) {
                    fixes.merge(FixType.DROPPED_ORPHAN_RESULT, 1, Integer::sum);
                    continue;
                }
                ToolExecutionResultMessage fixed = tr;
                if (!hasText(id)) {
                    fixed = tr.toBuilder().id(matched.id()).build();
                    fixes.merge(FixType.FILLED_NULL_RESULT_ID, 1, Integer::sum);
                }
                if (fixed.hasSingleText() && !hasText(fixed.text())) {
                    // builder 不允许 text/contents 并存，空白文本兜底整体重建（丢失的 attributes 本就为空）
                    fixed = ToolExecutionResultMessage.from(fixed.id(), fixed.toolName(), EMPTY_TOOL_RESULT_TEXT);
                    fixes.merge(FixType.REPLACED_BLANK_TEXT, 1, Integer::sum);
                }
                out.add(fixed);
            } else if (m instanceof AiMessage ai) {
                flushPending(out, pending, fixes);
                if (ai.hasToolExecutionRequests()) {
                    List<ToolExecutionRequest> rebuilt = new ArrayList<>(ai.toolExecutionRequests().size());
                    for (ToolExecutionRequest r : ai.toolExecutionRequests()) {
                        ToolExecutionRequest fixed = r;
                        if (!hasText(fixed.id())) {
                            fixed = fixed.toBuilder().id("call_fix_" + (synthSeq++)).build();
                            fixes.merge(FixType.FILLED_NULL_REQUEST_ID, 1, Integer::sum);
                        }
                        rebuilt.add(fixed);
                        pending.addLast(fixed);
                    }
                    out.add(ai.toBuilder().toolExecutionRequests(rebuilt).build());
                } else if (!hasText(ai.text())) {
                    // 既无文本又无工具调用的空消息只会招致参数拒绝，直接丢弃
                    fixes.merge(FixType.DROPPED_EMPTY_MESSAGE, 1, Integer::sum);
                } else {
                    out.add(ai);
                }
            } else if (m instanceof UserMessage um) {
                flushPending(out, pending, fixes);
                out.add(repairBlankUserMessage(um, fixes));
            } else {
                // SystemMessage 及其他类型原样保留
                out.add(m);
            }
        }
        flushPending(out, pending, fixes);
        ensureUserMessage(out, input, fixes, synthesizeUser);
        return new Result(List.copyOf(out), fixes);
    }

    /**
     * GLM 1214 防线：出站序列必须含至少一条 UserMessage。多轮工具调用后历史被裁剪
     * 可能只剩 system/assistant/tool——智谱等严格提供方直接 400。优先回插原序列里
     * 最后一条 user；全无则合成一条续跑提示（minimalSequence 的兜底取「最后一条消息」
     * 可能是 tool 结果，靠这里的合成兜住）。
     */
    private static void ensureUserMessage(List<ChatMessage> out, List<ChatMessage> original,
                                          Map<FixType, Integer> fixes, boolean synthesizeUser) {
        // 空/仅 system 的序列（新会话 bindStore 场景）不出站，不合成——否则幽灵 user
        // 会被持久化进记忆，后续每轮都带着
        boolean hasReal = out.stream().anyMatch(m -> !(m instanceof SystemMessage));
        if (!hasReal || out.stream().anyMatch(m -> m instanceof UserMessage)) {
            return;
        }
        UserMessage restored = null;
        for (int i = original.size() - 1; i >= 0; i--) {
            if (original.get(i) instanceof UserMessage um) {
                restored = um;
                break;
            }
        }
        if (restored == null) {
            if (!synthesizeUser) {
                // 记忆持久化路径：窗口本就无 user（如 system+纯工具对的崩溃残留）时原样保留，
                // 不把合成「继续。」写进记忆——出站防线由 SelfHealing 模型侧 sanitize 兜底
                return;
            }
            restored = UserMessage.from("继续。");
        }
        out.add(restored);
        fixes.merge(FixType.SYNTHESIZED_USER_MESSAGE, 1, Integer::sum);
    }

    /** 用户新消息（或助手消息）前把未回应的 tool_calls 补上"被中断"合成结果，否则网关必拒。 */
    private static void flushPending(List<ChatMessage> out, Deque<ToolExecutionRequest> pending,
                                     Map<FixType, Integer> fixes) {
        for (ToolExecutionRequest r : pending) {
            out.add(ToolExecutionResultMessage.from(r.id(), r.name(), INTERRUPTED_RESULT_TEXT));
            fixes.merge(FixType.SYNTHESIZED_INTERRUPTED_RESULT, 1, Integer::sum);
        }
        pending.clear();
    }

    /** 纯文本且空白的用户消息替换占位；带图片等多模态内容的不动。 */
    private static UserMessage repairBlankUserMessage(UserMessage um, Map<FixType, Integer> fixes) {
        boolean textOnly = um.contents().stream().allMatch(c -> c instanceof dev.langchain4j.data.message.TextContent);
        if (textOnly && !hasText(um.singleText()) && !um.contents().isEmpty()) {
            fixes.merge(FixType.REPLACED_BLANK_TEXT, 1, Integer::sum);
            return UserMessage.from(um.name(), EMPTY_USER_TEXT);
        }
        return um;
    }

    /**
     * 最后手段的最小合法序列：SystemMessage + 从最后一条 UserMessage 起的尾部。
     * 用于净化后仍被拒的降级重试；找不到 UserMessage 时保 system + 最后一条消息。
     */
    public static List<ChatMessage> minimalSequence(List<ChatMessage> messages) {
        List<ChatMessage> head = new ArrayList<>();
        int lastUser = -1;
        for (int i = 0; i < messages.size(); i++) {
            ChatMessage m = messages.get(i);
            if (m instanceof SystemMessage) {
                head.add(m);
            } else if (m instanceof UserMessage) {
                lastUser = i;
            }
        }
        List<ChatMessage> out = new ArrayList<>(head);
        if (lastUser >= 0) {
            out.addAll(messages.subList(lastUser, messages.size()));
        } else if (!messages.isEmpty()) {
            out.add(messages.get(messages.size() - 1));
        }
        return sanitize(out).messages();
    }

    /**
     * 是否工具轮数预算耗尽（langchain4j 1.18 ToolService 在循环顶部抛
     * "Something is wrong, exceeded N tool calling round trips (maxToolCallingRoundTrips)"）。
     * 这不是故障：第 N 轮的工具结果已完整写入记忆（序列无悬挂），续跑即可接。
     */
    public static boolean isRoundTripExhausted(Throwable e) {
        Throwable t = e;
        int depth = 0;
        while (t != null && depth++ < 10) {
            String msg = t.getMessage();
            if (msg != null && msg.contains("tool calling round trips")) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
            t = t.getCause();
        }
        return false;
    }

    /**
     * 是否"消息参数类"错误（1214「messages 参数非法」等，400 家族）——只有这类错误值得修复重试；
     * 余额不足/限流/网络中断不在此列，避免掩盖真实故障。沿 cause 链找。
     */
    public static boolean isMessageParamError(Throwable e) {
        Throwable t = e;
        int depth = 0;
        while (t != null && depth++ < 10) {
            String msg = t.getMessage();
            if (msg != null && looksLikeMessageParamError(msg, t)) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
            t = t.getCause();
        }
        return false;
    }

    /**
     * 是否「瞬态故障」类错误（超时/断连/上游 5xx/429）——重试有意义：网络抖动、网关
     * 瞬态过载等，原样重试大概率成功。与参数类（修序列）/超限类（压缩记忆）区分。
     * 单一事实源：{@link SelfHealingChatModel} / {@link SelfHealingStreamingChatModel}
     * 的瞬态重试与 {@code HiMateService} 的 onError 分流共用本判定。
     */
    public static boolean isTransientError(Throwable e) {
        Throwable t = e;
        int depth = 0;
        while (t != null && depth++ < 10) {
            String name = t.getClass().getName();
            if (name.endsWith("TimeoutException") || name.endsWith("ConnectException")
                    || name.endsWith("HttpTimeoutException") || name.endsWith("ClosedChannelException")
                    || name.endsWith("SocketException") || name.endsWith("EOFException")
                    || name.endsWith("StreamIdleTimeoutException")) {
                return true;
            }
            String msg = t.getMessage();
            if (msg != null) {
                String m = msg.toLowerCase(java.util.Locale.ROOT);
                if (m.contains("request timed out") || m.contains("connection reset")
                        || m.contains("broken pipe") || m.contains("timed out")
                        || m.contains("\"code\":429") || m.contains("\"code\":5")
                        || m.contains("http 429") || m.contains("http 5")) {
                    return true;
                }
            }
            if (t.getCause() == t) {
                break;
            }
            t = t.getCause();
        }
        return false;
    }

    /**
     * 是否「上下文超限」类错误（provider 400：context_length_exceeded / 超过最大上下文 等）。
     * 与消息参数非法区分：这类错误说明窗口装不下，修序列无用——只能压缩记忆后重发；
     * 估算器对中文偏乐观，只有 provider 的拒绝能校准真实水位（pi 的 overflow 恢复口径）。
     */
    public static boolean isContextOverflow(Throwable e) {
        Throwable t = e;
        int depth = 0;
        while (t != null && depth++ < 10) {
            String msg = t.getMessage();
            if (msg != null && looksLikeContextOverflow(msg)) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
            t = t.getCause();
        }
        return false;
    }

    private static boolean looksLikeContextOverflow(String msg) {
        String lower = msg.toLowerCase();
        // 归一化撇号：部分网关报 "longer than the model's context length"（agnes/openai 兼容）
        String flat = lower.replace("'", "").replace("’", "");
        return lower.contains("context_length_exceeded")
                || lower.contains("maximum context length")
                || flat.contains("longer than the models context length")
                || flat.contains("longer than the model context length")
                || lower.contains("context window")
                || lower.contains("reduce the length of the messages")
                || lower.contains("prompt is too long")
                || lower.contains("input is too long")
                || lower.contains("too many tokens")
                || lower.contains("exceeds the maximum")
                // agnes 上游自带的 256K 估算门（2026-12-12 实测：param.context_length=262144，
                // estimated_input 拒绝）——真超限但措辞不在旧词表，曾被当普通失败漏掉恢复链路
                || lower.contains("estimated input tokens exceed")
                || lower.contains("context_limit_rejection")
                || lower.contains("超过最大上下文")
                || lower.contains("上下文长度")
                || lower.contains("上下文超长")
                || lower.contains("输入过长");
    }

    private static boolean looksLikeMessageParamError(String msg, Throwable t) {
        if (msg.contains("\"code\":\"1214\"") || msg.contains("messages 参数非法") || msg.contains("参数非法")) {
            return true;
        }
        // 通用 400 + 明确指向 messages 字段的英文报错（OpenAI 兼容网关变体）
        if (t instanceof InvalidRequestException) {
            String lower = msg.toLowerCase();
            return lower.contains("messages") && (lower.contains("invalid") || lower.contains("must")
                    || lower.contains("required"));
        }
        return false;
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
