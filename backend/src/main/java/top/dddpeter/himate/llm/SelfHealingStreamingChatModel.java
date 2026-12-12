package top.dddpeter.himate.llm;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialThinkingContext;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.PartialToolCallContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 流式模型自愈装饰器：出站消息先净化；命中"消息参数类"错误（智谱 1214 等）且尚未向下游吐出
 * 任何增量内容时，自动修复重试——先原样重试一次（网关偶发误拒），再降级最小序列兜底。
 * 已开始输出后不再重试（避免下游重复渲染），非参数类错误原样透传。
 *
 * <p>重试在 onError 回调线程上同步发起：本仓库各流式实现（JDK HttpClient / HqaiHttpClient）
 * 的解析与回调都在调用方线程上执行，与正常调用同线程族，无回调线程池死锁风险。
 */
@Slf4j
public class SelfHealingStreamingChatModel implements StreamingChatModel {

    private static final int MAX_REPAIR_ATTEMPTS = 2;

    private final StreamingChatModel delegate;
    /** 可空（测试构造）：重试前丢弃回调线程上滞留的陈旧会话归属（评审黄档）。 */
    private final LlmStreamCancellation cancellation;
    /** 档案上下文窗口（token）；≤0 = 不做出站裁剪（旧构造兼容）。 */
    private final long contextWindow;

    public SelfHealingStreamingChatModel(StreamingChatModel delegate) {
        this(delegate, null, 0);
    }

    public SelfHealingStreamingChatModel(StreamingChatModel delegate, LlmStreamCancellation cancellation) {
        this(delegate, cancellation, 0);
    }

    public SelfHealingStreamingChatModel(StreamingChatModel delegate, LlmStreamCancellation cancellation,
            long contextWindow) {
        this.delegate = delegate;
        this.cancellation = cancellation;
        this.contextWindow = contextWindow;
    }

    @Override
    public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
        ChatRequest sanitized = OutboundBudgetTrimmer.apply(
                MessageSanitizer.withSanitizedMessages(request), contextWindow);
        delegate.chat(sanitized, new HealingHandler(handler, sanitized));
    }

    /** 转发 + 出错自愈。仅当本轮没有任何增量输出时才允许重试。 */
    private final class HealingHandler implements StreamingChatResponseHandler {

        private final StreamingChatResponseHandler out;
        private ChatRequest lastRequest;
        private int repairsLeft = MAX_REPAIR_ATTEMPTS;
        private final AtomicBoolean forwarded = new AtomicBoolean(false);
        private final AtomicBoolean settled = new AtomicBoolean(false);
        /**
         * 缓冲的完整工具调用：finishReason 只有到 onCompleteResponse 才揭晓（LENGTH → 整批判废），
         * 因此先收着不转发。工具调用本就产生在每轮流末尾，延迟到 complete-response 转发不改变
         * 执行时机（下游在 onCompleteResponse 里才等工具 futures）。
         */
        private final List<CompleteToolCall> pendingCompleteCalls = new ArrayList<>();

        HealingHandler(StreamingChatResponseHandler out, ChatRequest firstRequest) {
            this.out = out;
            this.lastRequest = firstRequest;
        }

        private void markForwarded() {
            forwarded.set(true);
        }

        @Override
        public void onPartialResponse(String token) {
            markForwarded();
            out.onPartialResponse(token);
        }

        @Override
        public void onPartialResponse(PartialResponse partial, PartialResponseContext context) {
            markForwarded();
            out.onPartialResponse(partial, context);
        }

        @Override
        public void onPartialThinking(PartialThinking thinking) {
            markForwarded();
            out.onPartialThinking(thinking);
        }

        @Override
        public void onPartialThinking(PartialThinking thinking, PartialThinkingContext context) {
            markForwarded();
            out.onPartialThinking(thinking, context);
        }

        @Override
        public void onPartialToolCall(PartialToolCall partial) {
            markForwarded();
            out.onPartialToolCall(partial);
        }

        @Override
        public void onPartialToolCall(PartialToolCall partial, PartialToolCallContext context) {
            markForwarded();
            out.onPartialToolCall(partial, context);
        }

        @Override
        public void onCompleteToolCall(CompleteToolCall complete) {
            // 参数垫片：框架解析/执行前归一化（围栏剥离/双重编码解包）；改写后换新事件暂存
            ToolExecutionRequest req = complete.toolExecutionRequest();
            String normalized = ToolArgumentNormalizer.normalizeArguments(req.arguments());
            if (normalized != req.arguments()) {
                req = req.toBuilder().arguments(normalized).build();
            }
            pendingCompleteCalls.add(new CompleteToolCall(complete.index(), req));
        }

        @Override
        public void onUnmappedRawEvent(Object event) {
            out.onUnmappedRawEvent(event);
        }

        @Override
        public void onCompleteResponse(ChatResponse response) {
            if (settled.compareAndSet(false, true)) {
                ChatResponse normalized = ToolArgumentNormalizer.normalizeResponse(response);
                if (ToolArgumentNormalizer.isTruncatedWithToolCalls(normalized)) {
                    // LENGTH 判废：缓冲的整批工具调用不转发（不执行、不产生工具事件），
                    // 响应剥离工具调用后照常到达下游（截断文本展示、记忆落库）
                    ChatResponse stripped = ToolArgumentNormalizer.stripToolCalls(normalized);
                    pendingCompleteCalls.clear();
                    out.onCompleteResponse(stripped);
                } else {
                    // 记忆一致性：响应里的参数已归一，执行的请求用同一份
                    List<ToolExecutionRequest> executed = normalized.aiMessage() == null
                            ? List.of() : normalized.aiMessage().toolExecutionRequests();
                    for (int i = 0; i < pendingCompleteCalls.size(); i++) {
                        CompleteToolCall c = pendingCompleteCalls.get(i);
                        if (i < executed.size()) {
                            c = new CompleteToolCall(c.index(), executed.get(i));
                        }
                        out.onCompleteToolCall(c);
                    }
                    pendingCompleteCalls.clear();
                    out.onCompleteResponse(normalized);
                }
            }
        }

        @Override
        public void onError(Throwable error) {
            if (settled.compareAndSet(false, true)) {
                if (forwarded.get() || repairsLeft <= 0 || !MessageSanitizer.isMessageParamError(error)) {
                    out.onError(error);
                    return;
                }
                repairsLeft--;
                boolean minimal = repairsLeft == 0;
                ChatRequest retryRequest = minimal
                        ? lastRequest.toBuilder()
                                .messages(MessageSanitizer.minimalSequence(lastRequest.messages()))
                                .build()
                        : lastRequest;
                log.warn("流式请求被拒，{}: 尝试 {}/{}, error={}",
                        minimal ? "降级最小序列（丢失较早上下文）" : "原样重试",
                        MAX_REPAIR_ATTEMPTS - repairsLeft, MAX_REPAIR_ATTEMPTS, error.getMessage());
                lastRequest = retryRequest;
                settled.set(false); // 重试后重新进入"未决"状态
                // 重试绕过 chatRequestTransformer（不会重新 arm）——先丢弃回调线程上可能
                // 滞留的陈旧会话归属（评审黄档）：防后续无关调用经 wrap() 把流登记到
                // 错误会话名下，cancelStream 杀错流
                if (cancellation != null) {
                    cancellation.consumeArmed();
                }
                delegate.chat(retryRequest, this);
                return;
            }
            // 已决后的迟到错误回调：透传给下游兜底（幂等由下游保证）
            out.onError(error);
        }
    }

    // ---- 透传 ----

    @Override
    public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
        delegate.doChat(request, handler);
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
