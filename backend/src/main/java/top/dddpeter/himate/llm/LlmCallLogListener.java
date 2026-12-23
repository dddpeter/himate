package top.dddpeter.himate.llm;

import dev.langchain4j.model.anthropic.AnthropicTokenUsage;
import dev.langchain4j.model.chat.listener.ChatModelErrorContext;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;
import dev.langchain4j.model.openai.OpenAiTokenUsage;
import dev.langchain4j.model.output.TokenUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.dddpeter.himate.db.LlmUsageStatsStore;

/**
 * 大模型调用日志与用量统计监听器：每次模型请求一行流水——请求期记起点与推理强度，
 * 响应期算耗时、取 token 用量（输入/输出/缓存/思考）落库，失败也落库（success=0）。
 *
 * <p>挂载点在 {@code ModelFactory}（chatModelOf / streamingChatModelOf 的 openai / anthropic / hqai 分支），
 * demo 预构建实例与连通性测试模型不挂。日志走专用 logger 名 {@code LLM_CALL}：
 * 在 himate.log 里 grep "LLM_CALL" 即得全量调用流水；两种关闭方式——
 * 配置 {@code himate.llm.call-log=false}（不挂载，重启生效），或
 * {@code logging.level.LLM_CALL=OFF}（只静默本监听，其余 INFO 级日志不受影响）。
 *
 * <p>落库走 {@link LlmUsageStatsStore}（旁路容错：写失败只 warn，绝不影响聊天链路）。
 * 思考开关口径：请求级 reasoningEffort = none 视为关闭，minimal~high 视为开启；
 * 请求未设置（NULL）时按档案推理模型标注（profileReasoningEnabled）兜底。
 *
 * <p>所有回调内部兜异常：监听器自身故障绝不能打断聊天链路，最多丢一行统计。
 */
public class LlmCallLogListener implements ChatModelListener {

    private static final Logger CALL_LOG = LoggerFactory.getLogger("LLM_CALL");

    /** 请求起点（nanoTime），经 attributes 贯穿请求生命周期，响应/失败期取差算耗时。 */
    static final Object ATTR_START_NANOS = "himate.callLog.startNanos";
    /** 请求消息条数，同上贯穿（工具循环的每一跳独立计一次调用）。 */
    static final Object ATTR_MESSAGE_COUNT = "himate.callLog.messageCount";
    /** 请求级推理强度（OpenAI 兼容协议从请求参数读；Anthropic 恒为 null）。 */
    static final Object ATTR_REASONING_EFFORT = "himate.callLog.reasoningEffort";
    /** 会话归属（P1-6）：transformer 在请求构建线程上塞入，onRequest 同线程读走转存 attributes。 */
    static final Object ATTR_SESSION_ID = "himate.callLog.sessionId";
    /** 回合归属（P1-6，agent_turns.id；无活跃回合为 null）。 */
    static final Object ATTR_TURN_ID = "himate.callLog.turnId";

    /**
     * 一次调用的会话/回合归属（P1-6）。调用方（AssistantRegistry 的 transformer）在
     * 请求构建线程上 {@link #setCurrent} 塞入——transformer 与每轮请求构建同线程执行
     * （含流式第 2+ 轮跑在 HTTP 回调线程上的场景，memoryId 是唯一可靠通道，与
     * CURRENT_SESSION_ID 同款坑），onRequest 同线程顺序读走即清。
     *
     * @param sessionId 会话 id（memoryId.toString）；null 表示无归属（旁路调用）
     * @param turnId    活跃回合 id；无活跃回合（闲聊会话）为 null
     */
    public record Attribution(String sessionId, String turnId) {
    }

    /** 归属传递的线程通道：请求构建线程设、onRequest 同线程读走即清（防线程池残留）。 */
    private static final ThreadLocal<Attribution> CURRENT = new ThreadLocal<>();

    /** transformer 侧入口：塞当前线程的调用归属（onRequest 消费后即清）。 */
    public static void setCurrent(String sessionId, String turnId) {
        CURRENT.set(new Attribution(sessionId, turnId));
    }

    private final String profileId;
    private final String protocol;
    private final String providerName;
    private final boolean profileReasoningEnabled;
    private final LlmUsageStatsStore statsStore;

    public LlmCallLogListener(String profileId, String protocol) {
        this(profileId, protocol, null, false, null);
    }

    public LlmCallLogListener(String profileId, String protocol, String providerName,
                              boolean profileReasoningEnabled, LlmUsageStatsStore statsStore) {
        this.profileId = profileId;
        this.protocol = protocol;
        this.providerName = providerName;
        this.profileReasoningEnabled = profileReasoningEnabled;
        this.statsStore = statsStore;
    }

    @Override
    public void onRequest(ChatModelRequestContext context) {
        try {
            context.attributes().put(ATTR_START_NANOS, System.nanoTime());
            context.attributes().put(ATTR_MESSAGE_COUNT, context.chatRequest().messages().size());
            context.attributes().put(ATTR_REASONING_EFFORT, reasoningEffortOf(context));
            // P1-6 归属捕获：transformer 在请求构建线程上塞入 ThreadLocal，本回调同线程
            // 顺序执行读走即清（防线程池复用串会话）；attributes 贯穿整个请求生命周期。
            Attribution attr = CURRENT.get();
            CURRENT.remove();
            if (attr != null) {
                context.attributes().put(ATTR_SESSION_ID, attr.sessionId());
                context.attributes().put(ATTR_TURN_ID, attr.turnId());
            }
        } catch (Exception e) {
            CURRENT.remove();
            CALL_LOG.debug("LLM 调用日志请求期记录失败（忽略）: {}", e.toString());
        }
    }

    @Override
    public void onResponse(ChatModelResponseContext context) {
        try {
            long costMs = costMs(context.attributes());
            Integer messageCount = messageCount(context.attributes());
            TokenUsage usage = context.chatResponse().metadata() != null
                    ? context.chatResponse().metadata().tokenUsage()
                    : null;
            String model = context.chatResponse().modelName();
            if (model == null) {
                model = context.chatRequest().modelName();
            }
            String effort = effortOf(context.attributes());
            boolean thinkingOn = thinkingOn(effort);
            String[] attr = attributionOf();
            Long in = usage == null || usage.inputTokenCount() == null
                    ? null : usage.inputTokenCount().longValue();
            Long out = usage == null || usage.outputTokenCount() == null
                    ? null : usage.outputTokenCount().longValue();
            Long total = usage == null || usage.totalTokenCount() == null
                    ? null : usage.totalTokenCount().longValue();
            Long cached = null;
            Long reasoning = null;
            if (usage instanceof OpenAiTokenUsage openai) {
                if (openai.inputTokensDetails() != null && openai.inputTokensDetails().cachedTokens() != null) {
                    cached = openai.inputTokensDetails().cachedTokens().longValue();
                }
                if (openai.outputTokensDetails() != null
                        && openai.outputTokensDetails().reasoningTokens() != null) {
                    reasoning = openai.outputTokensDetails().reasoningTokens().longValue();
                }
            } else if (usage instanceof AnthropicTokenUsage anthropic) {
                cached = anthropic.cacheReadInputTokens() == null
                        ? null : anthropic.cacheReadInputTokens().longValue();
            }
            record(new LlmUsageStatsStore.LlmCallRecord(
                    profileId, providerName, protocol, model, thinkingOn, effort, costMs,
                    in, out, cached, reasoning, total, true, null,
                    stringAttr(context.attributes(), ATTR_SESSION_ID),
                    stringAttr(context.attributes(), ATTR_TURN_ID),
                    attr[0], attr[1]));
            CALL_LOG.info("LLM 调用: profile={} protocol={} model={} 消息={} 耗时={}ms tokens(in/out/total)={}/{}/{}",
                    profileId, protocol, model,
                    messageCount == null ? -1 : messageCount,
                    costMs,
                    in == null ? -1 : in,
                    out == null ? -1 : out,
                    total == null ? -1 : total);
        } catch (Exception e) {
            CALL_LOG.debug("LLM 调用日志响应期记录失败（忽略）: {}", e.toString());
        }
    }

    @Override
    public void onError(ChatModelErrorContext context) {
        try {
            long costMs = costMs(context.attributes());
            String model = context.chatRequest().modelName();
            String effort = effortOf(context.attributes());
            String error = "[" + StreamErrorClassifier.classify(context.error()).name() + "] "
                    + context.error();
            String[] attr = attributionOf();
            record(new LlmUsageStatsStore.LlmCallRecord(
                    profileId, providerName, protocol, model, thinkingOn(effort), effort, costMs,
                    null, null, null, null, null, false, error,
                    stringAttr(context.attributes(), ATTR_SESSION_ID),
                    stringAttr(context.attributes(), ATTR_TURN_ID),
                    attr[0], attr[1]));
            CALL_LOG.warn("LLM 调用失败: profile={} protocol={} model={} 耗时={}ms error={}",
                    profileId, protocol, model, costMs, error);
        } catch (Exception e) {
            CALL_LOG.debug("LLM 调用日志失败期记录失败（忽略）: {}", e.toString());
        }
    }

    // ==================== 内部 ====================

    /** P1-2 归因：HTTP 层截获的响应头，同线程读走即清（实例按档案共享，不能存字段）。 */
    private String[] attributionOf() {
        String[] v = LlmResponseHeaders.take();
        return v == null ? new String[]{null, null} : v;
    }

    private void record(LlmUsageStatsStore.LlmCallRecord sample) {
        if (statsStore == null) {
            return;
        }
        try {
            statsStore.recordLlmCall(sample);
        } catch (Exception ignored) {
            // store 自身已容错，这里再兜一层（监听器绝不抛）
        }
    }

    /** 请求级推理强度：OpenAI 兼容协议从请求参数读，其余协议/未设置为 null。 */
    private static String reasoningEffortOf(ChatModelRequestContext context) {
        if (context.chatRequest().parameters() instanceof OpenAiChatRequestParameters params
                && params.reasoningEffort() != null) {
            return params.reasoningEffort();
        }
        return null;
    }

    /** P1-6 归属读取：attributes 缺失（旁路调用/未接线链路/demo 模型）返回 null。 */
    private static String stringAttr(java.util.Map<Object, Object> attributes, Object key) {
        Object value = attributes.get(key);
        return value instanceof String s ? s : null;
    }

    private static String effortOf(java.util.Map<Object, Object> attributes) {
        Object value = attributes.get(ATTR_REASONING_EFFORT);
        return value instanceof String s ? s : null;
    }

    /** 思考开关口径：effort=none 关；minimal~high 开；未设置按档案推理标注兜底。 */
    private boolean thinkingOn(String effort) {
        if (effort == null) {
            return profileReasoningEnabled;
        }
        return !"none".equalsIgnoreCase(effort);
    }

    private static long costMs(java.util.Map<Object, Object> attributes) {
        Object start = attributes.get(ATTR_START_NANOS);
        return start instanceof Long begin ? (System.nanoTime() - begin) / 1_000_000L : -1L;
    }

    private static Integer messageCount(java.util.Map<Object, Object> attributes) {
        Object value = attributes.get(ATTR_MESSAGE_COUNT);
        return value instanceof Integer count ? count : null;
    }
}
