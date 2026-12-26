package top.dddpeter.himate.llm;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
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
import dev.langchain4j.model.output.FinishReason;
import lombok.extern.slf4j.Slf4j;
import top.dddpeter.himate.config.AgentTuningSettings;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 流式模型自愈装饰器：出站消息先净化；命中"消息参数类"错误（智谱 1214 等）且尚未向下游吐出
 * 任何增量内容时，自动修复重试——先原样重试一次（网关偶发误拒），再降级最小序列兜底。
 * 已开始输出后不再重试（避免下游重复渲染），非参数类错误原样透传。
 *
 * <p>瞬态故障（超时/断连/5xx/429）按 {@link LlmTransientRetry} 的策略原样重试：指数退避封顶
 * 加抖动，次数与封顶可配（PLAN-AUTO-PLAN-EXECUTE T6）——短时抖动在步骤内消化，
 * 不必每失败一次就吃掉一段续跑。每次重试向会话监听推事件，前端据此提示「稍后自动重试」。
 *
 * <p>重试在 onError 回调线程上同步发起：本仓库各流式实现（JDK HttpClient / HqaiHttpClient）
 * 的解析与回调都在调用方线程上执行，与正常调用同线程族，无回调线程池死锁风险。
 */
@Slf4j
public class SelfHealingStreamingChatModel implements StreamingChatModel {

    private static final int MAX_REPAIR_ATTEMPTS = 2;
    /** 空响应（无正文且无工具调用）最大原样重试次数：独立计数，与参数类修复/瞬态重试互不挤占。 */
    private static final int MAX_EMPTY_RETRIES = 2;
    /** 未注入策略对象时的瞬态重试次数与退避封顶（与设置项默认值同口径）。 */
    private static final int DEFAULT_TRANSIENT_RETRIES = AgentTuningSettings.DEFAULT_LLM_TRANSIENT_RETRIES;
    private static final long DEFAULT_BACKOFF_MAX_MS = AgentTuningSettings.DEFAULT_LLM_BACKOFF_MAX_MS;
    /** 空响应重试的事件码（与 StreamErrorClassifier.Code 同名，前端据此选提示文案）。 */
    private static final String EMPTY_RESPONSE_CODE = "EMPTY_RESPONSE";

    private final StreamingChatModel delegate;
    /** 可空（测试构造）：重试前丢弃回调线程上滞留的陈旧会话归属（评审黄档）。 */
    private final LlmStreamCancellation cancellation;
    /** 可空（测试构造）：瞬态重试策略与重试事件通道；空则走内置默认且不发事件。 */
    private final LlmTransientRetry retry;

    public SelfHealingStreamingChatModel(StreamingChatModel delegate) {
        this(delegate, null, null);
    }

    public SelfHealingStreamingChatModel(StreamingChatModel delegate, LlmStreamCancellation cancellation) {
        this(delegate, cancellation, null);
    }

    public SelfHealingStreamingChatModel(StreamingChatModel delegate, LlmStreamCancellation cancellation,
                                         LlmTransientRetry retry) {
        this.delegate = delegate;
        this.cancellation = cancellation;
        this.retry = retry;
    }

    @Override
    public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
        ChatRequest sanitized = MessageSanitizer.withSanitizedMessages(request);
        // 会话归属：此刻与 transformer 的 armCurrent 同线程顺序执行，归属尚未被 HttpClient 入口消费
        String sessionId = cancellation == null ? null : cancellation.peekArmed();
        delegate.chat(sanitized, new HealingHandler(handler, sanitized, sessionId));
    }

    /** 退避等待（单独成法：单测以子类替身免真睡，只记录时长）。 */
    protected void sleepBackoff(long backoffMs) throws InterruptedException {
        Thread.sleep(backoffMs);
    }

    /** 转发 + 出错自愈。仅当本轮没有任何增量输出时才允许重试。 */
    private final class HealingHandler implements StreamingChatResponseHandler {

        private final StreamingChatResponseHandler out;
        private final String sessionId;
        private ChatRequest lastRequest;
        private int repairsLeft = MAX_REPAIR_ATTEMPTS;
        /** 瞬态故障（超时/断连/5xx/429）原样重试次数，与参数类修复独立计数。 */
        private int transientRetriesLeft = maxTransientRetries();
        /** 空响应原样重试次数：独立计数，与参数类修复/瞬态重试互不挤占。 */
        private int emptyRetriesLeft = MAX_EMPTY_RETRIES;
        private final AtomicBoolean forwarded = new AtomicBoolean(false);
        private final AtomicBoolean settled = new AtomicBoolean(false);
        /**
         * 缓冲的完整工具调用：finishReason 只有到 onCompleteResponse 才揭晓（LENGTH → 整批判废），
         * 因此先收着不转发。工具调用本就产生在每轮流末尾，延迟到 complete-response 转发不改变
         * 执行时机（下游在 onCompleteResponse 里才等工具 futures）。
         */
        private final List<CompleteToolCall> pendingCompleteCalls = new ArrayList<>();

        HealingHandler(StreamingChatResponseHandler out, ChatRequest firstRequest, String sessionId) {
            this.out = out;
            this.lastRequest = firstRequest;
            this.sessionId = sessionId;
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
                // 空响应（无正文且无工具调用）：agent 循环会把它当正常结束静默收尾，对话就此终止。
                // pendingCompleteCalls 非空说明已收到完整工具调用（onCompleteToolCall 转发过），
                // 不是空轮——不得重试，否则 clear() 会把该轮工具调用彻底丢弃（评审 #1）。
                // CONTENT_FILTER 是确定性拦截，重试必然同样失败，白烧 token（评审 #3）。
                if (isEmptyResponse(normalized) && pendingCompleteCalls.isEmpty()
                        && normalized.finishReason() != FinishReason.CONTENT_FILTER
                        && emptyRetriesLeft > 0 && !forwarded.get()) {
                    emptyRetriesLeft--;
                    int attempt = MAX_EMPTY_RETRIES - emptyRetriesLeft;
                    long backoffMs = backoffFor(attempt);
                    log.warn("流式请求返回空响应（无正文且无工具调用），{}ms 后原样重试: 尝试 {}/{}",
                            backoffMs, attempt, MAX_EMPTY_RETRIES);
                    fireRetry(attempt, MAX_EMPTY_RETRIES, backoffMs, EMPTY_RESPONSE_CODE);
                    dropStaleSession();
                    pendingCompleteCalls.clear();
                    settled.set(false); // 重试后重新进入"未决"状态
                    retryAfter(backoffMs, lastRequest);
                    return;
                }
                if (isEmptyResponse(normalized) && !forwarded.get()) {
                    // 透传前的可观测性：空轮到达下游会被 agent 循环当正常结束静默收尾，
                    // 用户看到「空白回复」毫无提示（评审 #4）。至少留一条告警日志便于回溯。
                    log.warn("空响应透传下游（重试耗尽或被拦）: retriesLeft={} finishReason={} pendingTools={}",
                            emptyRetriesLeft, normalized.finishReason(), pendingCompleteCalls.size());
                }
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
            if (!settled.compareAndSet(false, true)) {
                // 已决后的迟到错误回调：透传给下游兜底（幂等由下游保证）
                out.onError(error);
                return;
            }
            if (forwarded.get()) {
                out.onError(error);
                return;
            }
            // 参数类错误（1214「messages 参数非法」等）：修复重试——原样一次后降级最小序列兜底
            if (MessageSanitizer.isMessageParamError(error)) {
                if (repairsLeft <= 0) {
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
                dropStaleSession();
                settled.set(false); // 重试后重新进入"未决"状态
                delegate.chat(retryRequest, this);
                return;
            }
            // 瞬态故障（超时/断连/5xx/429）：原样重试有限次（指数退避），耗尽才透传收尾。
            // 零产出场景（首包前就失败）下避免单次网络抖动直接判 UPSTREAM_UNREACHABLE 硬卡，
            // 让会话多撑几轮；多次都失败才交回外层收尾（HiMateService 的 transient 分流）。
            if (MessageSanitizer.isTransientError(error) && transientRetriesLeft > 0) {
                transientRetriesLeft--;
                int attemptsMax = maxTransientRetries();
                int attempt = attemptsMax - transientRetriesLeft;
                long backoffMs = backoffFor(attempt);
                String code = StreamErrorClassifier.classify(error).name();
                log.warn("流式请求瞬态故障（{}），{}ms 后原样重试: 尝试 {}/{}, error={}",
                        code, backoffMs, attempt, attemptsMax, error.getMessage());
                fireRetry(attempt, attemptsMax, backoffMs, code);
                dropStaleSession();
                settled.set(false); // 重试后重新进入"未决"状态
                retryAfter(backoffMs, lastRequest);
                return;
            }
            out.onError(error);
        }

        private int maxTransientRetries() {
            return retry == null ? DEFAULT_TRANSIENT_RETRIES : retry.maxRetries();
        }

        /** 第 attempt 次重试的退避（指数封顶 + 抖动；策略对象每次现读，运行时改设置即时生效）。 */
        private long backoffFor(int attempt) {
            return LlmTransientRetry.backoffMs(attempt,
                    retry == null ? DEFAULT_BACKOFF_MAX_MS : retry.backoffMaxMs(), Math.random());
        }

        /** 重试事件：推给该会话的监听（前端过程区据此提示），无监听静默。 */
        private void fireRetry(int attempt, int attemptsMax, long backoffMs, String code) {
            if (retry != null) {
                retry.fire(sessionId, attempt, attemptsMax, backoffMs, code);
            }
        }

        /** 重试前丢弃回调线程上滞留的陈旧会话归属（评审黄档）：重试绕过 chatRequestTransformer
         *  不会重新 arm，残留值会被后续无关调用经 wrap() 消费，把流登记到错误会话名下，
         *  cancelStream 杀错流。 */
        private void dropStaleSession() {
            if (cancellation != null) {
                cancellation.consumeArmed();
            }
        }

        /** 退避后原样重试：退避在回调线程同步 sleep——本仓库各流式实现（JDK HttpClient /
         *  HqaiHttpClient）的解析与回调都在调用方线程上执行，与正常调用同线程族，无死锁风险；
         *  退避中被中断则放弃重试、以该中断异常收尾。
         *
         *  <p>退避与读空闲看门狗的关系（2026-12-27 评审 P2-2 核验，勿再重查）：<b>重试跳不登记
         *  看门狗、也轮不到它掐</b>——三重依据：①退避最长 = 封顶 30s ×（1+10% 抖动）≈ 33s，
         *  远小于看门狗 90s 空闲阈值，单跳退避期内不可能触发；②首跳失败即回调 onError，
         *  {@code StopCapableHttpClient} 的 settled CAS 已把 InFlight 出表、看门狗随之取消，
         *  退避期间根本没有在看的流；③重试跳经 {@link #dropStaleSession()} 后 wrap() 拿不到
         *  归属（consumeArmed 落空），走 AttributionListener 纯透传、不登记新看门狗——
         *  重试请求由模型客户端自身的读超时兜底，与正常请求同一防线。 */
        private void retryAfter(long backoffMs, ChatRequest request) {
            try {
                sleepBackoff(backoffMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                log.warn("瞬态重试退避被中断，放弃重试直接收尾: {}", ie.getMessage());
                out.onError(ie);
                return;
            }
            delegate.chat(request, this);
        }
    }

    // ---- 透传 ----

    /**
     * 空响应判定：AiMessage 缺失，或正文与工具调用全空。有 thinking 而无正文/工具调用时也算空——
     * thinking 不落 Agent 记忆，模型只出思考就收口，agent 循环同样会静默终止。
     */
    private static boolean isEmptyResponse(ChatResponse response) {
        if (response == null || response.aiMessage() == null) {
            return true;
        }
        AiMessage msg = response.aiMessage();
        String thinking = msg.thinking();
        return (msg.text() == null || msg.text().isBlank())
                && msg.toolExecutionRequests().isEmpty()
                && (thinking == null || thinking.isBlank());
    }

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
