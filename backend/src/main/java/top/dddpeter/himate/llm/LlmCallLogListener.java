package top.dddpeter.himate.llm;

import dev.langchain4j.model.chat.listener.ChatModelErrorContext;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.output.TokenUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 大模型调用日志监听器：每次模型请求一行流水——请求期记起点，响应期算耗时并取 token 用量，失败记 WARN。
 *
 * <p>挂载点在 {@code ModelFactory}（chatModelOf / streamingChatModelOf 的 openai / anthropic / hqai 分支），
 * demo 预构建实例与连通性测试模型不挂。日志走专用 logger 名 {@code LLM_CALL}：
 * 在 himate.log 里 grep "LLM_CALL" 即得全量调用流水；两种关闭方式——
 * 配置 {@code himate.llm.call-log=false}（不挂载，重启生效），或
 * {@code logging.level.LLM_CALL=OFF}（只静默本监听，其余 INFO 级日志不受影响）。
 *
 * <p>所有回调内部兜异常：监听器自身故障绝不能打断聊天链路，最多丢一行日志。
 */
public class LlmCallLogListener implements ChatModelListener {

    private static final Logger CALL_LOG = LoggerFactory.getLogger("LLM_CALL");

    /** 请求起点（nanoTime），经 attributes 贯穿请求生命周期，响应/失败期取差算耗时。 */
    static final Object ATTR_START_NANOS = "himate.callLog.startNanos";
    /** 请求消息条数，同上贯穿（工具循环的每一跳独立计一次调用）。 */
    static final Object ATTR_MESSAGE_COUNT = "himate.callLog.messageCount";

    private final String profileId;
    private final String protocol;

    public LlmCallLogListener(String profileId, String protocol) {
        this.profileId = profileId;
        this.protocol = protocol;
    }

    @Override
    public void onRequest(ChatModelRequestContext context) {
        try {
            context.attributes().put(ATTR_START_NANOS, System.nanoTime());
            context.attributes().put(ATTR_MESSAGE_COUNT, context.chatRequest().messages().size());
        } catch (Exception e) {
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
            CALL_LOG.info("LLM 调用: profile={} protocol={} model={} 消息={} 耗时={}ms tokens(in/out/total)={}/{}/{}",
                    profileId, protocol, model,
                    messageCount == null ? -1 : messageCount,
                    costMs,
                    usage == null || usage.inputTokenCount() == null ? -1 : usage.inputTokenCount(),
                    usage == null || usage.outputTokenCount() == null ? -1 : usage.outputTokenCount(),
                    usage == null || usage.totalTokenCount() == null ? -1 : usage.totalTokenCount());
        } catch (Exception e) {
            CALL_LOG.debug("LLM 调用日志响应期记录失败（忽略）: {}", e.toString());
        }
    }

    @Override
    public void onError(ChatModelErrorContext context) {
        try {
            CALL_LOG.warn("LLM 调用失败: profile={} protocol={} model={} 耗时={}ms error={}",
                    profileId, protocol, context.chatRequest().modelName(),
                    costMs(context.attributes()), context.error().toString());
        } catch (Exception e) {
            CALL_LOG.debug("LLM 调用日志失败期记录失败（忽略）: {}", e.toString());
        }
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
