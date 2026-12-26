package top.dddpeter.himate.llm;

import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import top.dddpeter.himate.service.UserStoppedException;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 可物理取消的 {@link HttpClient} 装饰器：把 langchain4j HTTP 层「被模型层丢弃」的
 * SSE 取消通道（{@code ServerSentEventContext.parsingHandle()}）接出来交给
 * {@link LlmStreamCancellation} 按会话登记，令 {@code cancelStream} 能掐断在途 LLM
 * 调用——正在生成的思考/正文当刻停止，而非余热跑完。
 *
 * <p>包装只做三件事：① execute 期即把在途流登记到会话名下（叫停不必等首个事件），
 * 首个事件捕获 parsingHandle；② 被取消后的终态（解析器关流触发的
 * {@code onError(IOException)}，或循环检查 isCancelled 后的提前 {@code onClose}）一律
 * 翻译为 {@link UserStoppedException}——上游 {@code HiMateService.onError} 的
 * userStopped 专路（回合标 INTERRUPTED + 立即放锁）正好接住，<b>绝不</b>让半截回答
 * 走正常完成路径落库；③ 终态一次性守卫（取消路径上解析器可能先 onError 再补 onClose）。
 *
 * <p>归属未知的调用（自愈重试在回调线程上直发、媒体链路、无会话上下文）不包装、
 * 原样透传，维持既有余热语义。由 {@link StopCapableHttpClientBuilder} 注入
 * {@code OpenAiStreamingChatModel/AnthropicStreamingChatModel} 等构建器。
 */
public class StopCapableHttpClient implements HttpClient {

    private final HttpClient delegate;
    private final LlmStreamCancellation cancellation;

    public StopCapableHttpClient(HttpClient delegate, LlmStreamCancellation cancellation) {
        this.delegate = delegate;
        this.cancellation = cancellation;
    }

    @Override
    public SuccessfulHttpResponse execute(HttpRequest request) {
        // 同步路径同样消费武装标记：防池化线程上残留的归属串到后续无关调用
        cancellation.consumeArmed();
        SuccessfulHttpResponse resp = delegate.execute(request);
        LlmResponseHeaders.capture(resp.headers());
        return resp;
    }

    @Override
    public void execute(HttpRequest request, ServerSentEventListener listener) {
        delegate.execute(request, wrap(listener));
    }

    @Override
    public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
        delegate.execute(request, parser, wrap(listener));
    }

    /** 归属已知才包装（execute 期即登记——叫停不必等首个事件，连接建立后的思考窗口就够得着）；
     * 未武装（自愈重试/媒体/无会话链路）原样透传，维持余热语义。 */
    private ServerSentEventListener wrap(ServerSentEventListener listener) {
        String sessionId = cancellation.consumeArmed();
        if (sessionId == null) {
            // 未归属链路不登记取消，但仍要捕获归因头——否则这类调用的 trace_id 恒为 null
            return new AttributionListener(listener);
        }
        LlmStreamCancellation.InFlight flight = new LlmStreamCancellation.InFlight();
        cancellation.register(sessionId, flight);
        return new SessionTrackingListener(sessionId, listener, flight);
    }

    /** 无归属链路的归因捕获：只把响应头搬到事件/终态回调线程，不做取消登记。 */
    private static final class AttributionListener implements ServerSentEventListener {

        private final ServerSentEventListener delegate;
        private volatile String[] capturedHeaders;
        private boolean attributionPublished;

        AttributionListener(ServerSentEventListener delegate) {
            this.delegate = delegate;
        }

        @Override
        public void onOpen(SuccessfulHttpResponse response) {
            capturedHeaders = LlmResponseHeaders.extract(response.headers());
            delegate.onOpen(response);
        }

        @Override
        public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
            publishOnce();
            delegate.onEvent(event, context);
        }

        @Override
        public void onClose() {
            publishOnce();
            delegate.onClose();
        }

        @Override
        public void onError(Throwable error) {
            publishOnce();
            delegate.onError(error);
        }

        private void publishOnce() {
            if (attributionPublished) {
                return;
            }
            attributionPublished = true;
            LlmResponseHeaders.publish(capturedHeaders);
        }
    }

    /** 会话归属监听器：首帧捕获解析句柄；叫停后的终态翻译为 UserStoppedException。 */
    private final class SessionTrackingListener implements ServerSentEventListener {

        private final String sessionId;
        private final ServerSentEventListener delegate;
        private final LlmStreamCancellation.InFlight flight;
        /** 终态一次性守卫：取消路径上解析器可能先 onError（关流异常）再补 onClose。 */
        private final AtomicBoolean settled = new AtomicBoolean(false);
        /** 句柄是否已捕获（解析线程单线程回调，普通字段即可）。 */
        private boolean handleBound;
        /** 归因响应头（onOpen 线程写入，首个事件/终态回调线程读取并发布）。 */
        private volatile String[] capturedHeaders;
        /** 归因对是否已发布（避免重复发布）。 */
        private boolean attributionPublished;

        SessionTrackingListener(String sessionId, ServerSentEventListener delegate,
                                LlmStreamCancellation.InFlight flight) {
            this.sessionId = sessionId;
            this.delegate = delegate;
            this.flight = flight;
        }

        @Override
        public void onOpen(SuccessfulHttpResponse response) {
            // P1-2 归因：onOpen 跑在 sendAsync 完成线程上，与 SSE 事件回调线程（listener 所在线程）
            // 不同——先存实例字段，等首个事件/终态回调（与 ChatModelListener 同链同线程）再发布
            capturedHeaders = LlmResponseHeaders.extract(response.headers());
            // 读空闲看门狗（PLAN-LLM-STREAM-IDLE-WATCHDOG）：响应头到达即登记——
            // JDK HttpClient 的 readTimeout 是整请求超时，头到了就不管流式读取，上游静默挂死
            // 只能靠这里掐断。空闲计时从响应头到达起算（连接建立耗时不吃空闲预算）。
            flight.touch();
            flight.terminalDriver = this::onErrorByWatchdog;
            cancellation.scheduleIdleWatch(sessionId, flight);
            delegate.onOpen(response);
        }

        /** 看门狗兜底收口入口：cancel 后解析器仍不报终态时由看门狗线程调用（settled CAS 保证只到一次）。 */
        private void onErrorByWatchdog() {
            onError(new StreamIdleTimeoutException(cancellation.streamIdleTimeoutMs()));
        }

        @Override
        public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
            publishOnce();
            // 续租：每个事件刷新空闲计时（思考模型的 onPartialThinking 也走这里，天然算有活动）
            flight.touch();
            if (context != null && context.parsingHandle() != null && !handleBound) {
                handleBound = true;
                flight.bind(context.parsingHandle());
                if (flight.isCancelledByUser() || flight.isIdleTimedOut()) {
                    // 叫停/挂死落在首事件前的窗口（标记在 execute 期或看门狗置位后）：
                    // 此刻才拿到句柄，立即补刀掐断，事件不再转发
                    flight.cancelHandle();
                    return;
                }
            }
            delegate.onEvent(event, context);
        }

        @Override
        public void onClose() {
            publishOnce();
            if (!settled.compareAndSet(false, true)) {
                return;
            }
            flight.settled = true;
            cancellation.cancelIdleWatch(flight);
            cancellation.deregister(sessionId, flight);
            if (flight.isCancelledByUser()) {
                // 取消引发的提前收口绝不能走正常完成路径——半截思考/正文会被当完整轮落库
                delegate.onError(new UserStoppedException());
            } else if (flight.isIdleTimedOut()) {
                // 上游挂死掐断：故障不是用户意图，走瞬态错误分流（有产出则自动续跑）
                delegate.onError(new StreamIdleTimeoutException(cancellation.streamIdleTimeoutMs()));
            } else {
                delegate.onClose();
            }
        }

        @Override
        public void onError(Throwable error) {
            publishOnce();
            if (!settled.compareAndSet(false, true)) {
                return;
            }
            flight.settled = true;
            cancellation.cancelIdleWatch(flight);
            cancellation.deregister(sessionId, flight);
            // 翻译优先级：用户停止 > 挂死 > 原样透传（用户先点停止、看门狗后触发时以用户意图为准）
            delegate.onError(flight.isCancelledByUser() ? new UserStoppedException()
                    : flight.isIdleTimedOut() ? new StreamIdleTimeoutException(cancellation.streamIdleTimeoutMs())
                    : error);
        }

        /** 归因对一次性发布到当前线程（与 ChatModelListener 回调同链同线程）。 */
        private void publishOnce() {
            if (attributionPublished) {
                return;
            }
            attributionPublished = true;
            LlmResponseHeaders.publish(capturedHeaders);
        }
    }
}
