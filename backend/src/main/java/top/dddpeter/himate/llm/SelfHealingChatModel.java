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

    private final ChatModel delegate;
    /** 档案上下文窗口（token）；≤0 = 不做出站裁剪（测试构造兼容）。 */
    private final long contextWindow;

    public SelfHealingChatModel(ChatModel delegate) {
        this(delegate, 0);
    }

    public SelfHealingChatModel(ChatModel delegate, long contextWindow) {
        this.delegate = delegate;
        this.contextWindow = contextWindow;
    }

    @Override
    public ChatResponse chat(ChatRequest request) {
        return chatWithHealing(request, delegate::chat);
    }

    @Override
    public ChatResponse chat(ChatRequest request, ChatRequestOptions options) {
        return chatWithHealing(request, r -> delegate.chat(r, options));
    }

    /** 净化 → 出站预算裁剪 → 首次调用 → 参数类错误时原样重试 → 仍拒则降级最小序列兜底。响应出站前过工具守卫。 */
    private ChatResponse chatWithHealing(ChatRequest request,
                                         java.util.function.Function<ChatRequest, ChatResponse> call) {
        ChatRequest prepared = OutboundBudgetTrimmer.apply(
                MessageSanitizer.withSanitizedMessages(request), contextWindow);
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
