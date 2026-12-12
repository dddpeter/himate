package top.dddpeter.himate.llm;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatRequestOptions;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.ModelProvider;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Set;

/**
 * 同步模型自愈装饰器：出站消息先净化；命中"消息参数类"错误（智谱 1214 等）时自动修复重试——
 * 先原样重试一次（网关偶发误拒），再降级最小序列（SystemMessage + 最后一条 UserMessage）兜底。
 * 非参数类错误（余额/限流/网络）原样抛出，不掩盖真实故障。
 */
@Slf4j
public class SelfHealingChatModel implements ChatModel {

    private static final int MAX_TRANSIENT_RETRIES = 2;
    /** 瞬态重试退避基数（毫秒），实际等待 = 基数 × 尝试序号。 */
    private static final long TRANSIENT_BACKOFF_BASE_MS = 500;

    private final ChatModel delegate;

    public SelfHealingChatModel(ChatModel delegate) {
        this.delegate = delegate;
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        return chatWithHealing(request, delegate::chat);
    }

    @Override
    public ChatResponse chat(ChatRequest request, ChatRequestOptions options) {
        return chatWithHealing(request, r -> delegate.chat(r, options));
    }

    /**
     * 净化 → 调用 → 瞬态故障（超时/断连/5xx/429）原样退避重试有限次，耗尽才抛；
     * 参数类错误在 {@link #healParamErrors} 内自愈（原样一次后降级最小序列）。
     * 响应出站前过工具守卫。瞬态与参数分支互斥（参数类先判），单次异常只按一类处理。
     */
    private ChatResponse chatWithHealing(ChatRequest request,
                                         java.util.function.Function<ChatRequest, ChatResponse> call) {
        ChatRequest prepared = MessageSanitizer.withSanitizedMessages(request);
        for (int attempt = 1; ; attempt++) {
            try {
                return healParamErrors(prepared, call);
            } catch (Exception e) {
                // 非瞬态（参数类已内部处理完、或余额/配置等真实故障）立即抛出，不掩盖
                if (!MessageSanitizer.isTransientError(e) || attempt > MAX_TRANSIENT_RETRIES) {
                    throw e;
                }
                long backoffMs = TRANSIENT_BACKOFF_BASE_MS * attempt;
                log.warn("同步请求瞬态故障，{}ms 后原样重试: 尝试 {}/{}, error={}",
                        backoffMs, attempt, MAX_TRANSIENT_RETRIES, summary(e));
                sleepQuiet(backoffMs);
            }
        }
    }

    /** 参数类错误自愈：原样重试一次（网关偶发误拒），仍拒则降级最小序列兜底。非参数类异常原样抛出。 */
    private ChatResponse healParamErrors(ChatRequest prepared,
                                         java.util.function.Function<ChatRequest, ChatResponse> call) {
        try {
            return ToolArgumentNormalizer.guard(call.apply(prepared));
        } catch (Exception first) {
            if (!MessageSanitizer.isMessageParamError(first)) {
                throw first;
            }
            log.warn("模型拒绝消息序列，原样重试: error={}", summary(first));
            try {
                return ToolArgumentNormalizer.guard(call.apply(prepared));
            } catch (Exception second) {
                if (!MessageSanitizer.isMessageParamError(second)) {
                    throw second;
                }
                ChatRequest minimal = prepared.toBuilder()
                        .messages(MessageSanitizer.minimalSequence(prepared.messages()))
                        .build();
                log.warn("原样重试仍被拒，降级最小序列（丢失较早上下文）: {} 条 → {} 条, error={}",
                        prepared.messages().size(), minimal.messages().size(), summary(second));
                return ToolArgumentNormalizer.guard(call.apply(minimal));
            }
        }
    }

    /** 退避 sleep；被中断则恢复中断标志并抛 {@link IllegalStateException} 收尾（不静默吞中断）。 */
    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("同步调用退避被中断", ie);
        }
    }

    private static String summary(Throwable t) {
        String msg = t.getMessage();
        return msg == null ? t.getClass().getSimpleName()
                : (msg.length() > 300 ? msg.substring(0, 300) + "…" : msg);
    }

    // ---- 透传：让 AiServices 的参数覆盖、监听器、能力声明照常工作 ----

    @Override
    public ChatResponse doChat(ChatRequest request) {
        return delegate.doChat(request);
    }

    @Override
    public ChatRequestParameters defaultRequestParameters() {
        return delegate.defaultRequestParameters();
    }

    @Override
    public List<ChatModelListener> listeners() {
        return delegate.listeners();
    }

    @Override
    public ModelProvider provider() {
        return delegate.provider();
    }

    @Override
    public Set<Capability> supportedCapabilities() {
        return delegate.supportedCapabilities();
    }
}
