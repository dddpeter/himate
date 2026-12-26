package top.dddpeter.himate.llm;

import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParsingHandle;
import org.junit.jupiter.api.Test;
import top.dddpeter.himate.service.UserStoppedException;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 读空闲看门狗测试（PLAN-LLM-STREAM-IDLE-WATCHDOG）：上游流式响应静默挂死
 * （头已到、吐了一部分后不再发事件）时，看门狗在阈值内掐断并翻译为
 * {@link StreamIdleTimeoutException}（瞬态错误，走自动续跑），而不是等 5 分钟租约
 * 强制收割后当「用户停止」收口。
 */
class StopCapableHttpClientIdleTest {

    private static final long AWAIT_MS = 3000L;

    @Test
    void 空闲超阈值后掐断并翻译为瞬态错误() throws Exception {
        LlmStreamCancellation c = new LlmStreamCancellation();
        c.setStreamIdleTimeoutMs(200);
        Decorated d = armed(c, "s1");
        FakeHandle handle = new FakeHandle();
        d.feedEvent(handle);

        assertTrue(waitUntil(handle::isCancelledFlag, AWAIT_MS), "看门狗应在阈值内 cancel 句柄");
        // 关流断连后解析器的典型表现：IOException onError
        d.wrapped().onError(new IOException("stream closed"));

        assertInstanceOf(StreamIdleTimeoutException.class, d.sink.error,
                "挂死终态必须是瞬态错误（有产出则自动续跑），不是用户停止");
        assertEquals(0, d.sink.closeCalls, "挂死路径不得走正常完成——半截回答会被当完整轮落库");
        assertEquals(0, c.inFlightCount("s1"), "收口后登记表清空");
    }

    @Test
    void 持续有事件的流不被误杀() throws Exception {
        LlmStreamCancellation c = new LlmStreamCancellation();
        c.setStreamIdleTimeoutMs(300);
        Decorated d = armed(c, "s1");
        FakeHandle handle = new FakeHandle();
        for (int i = 0; i < 6; i++) {
            d.feedEvent(handle);
            Thread.sleep(100);
        }
        assertFalse(handle.isCancelledFlag(), "持续有事件的流绝不能被看门狗误杀");
        assertNull(d.sink.error, "续租期间不应有错误");

        d.wrapped().onClose();
        assertEquals(1, d.sink.closeCalls, "自然收尾照常 onClose");
    }

    @Test
    void 用户停止优先于挂死判定() {
        LlmStreamCancellation c = new LlmStreamCancellation();
        c.setStreamIdleTimeoutMs(200);
        Decorated d = armed(c, "s1");
        d.feedEvent(new FakeHandle());

        c.cancel("s1");
        d.wrapped().onError(new IOException("stream closed"));

        assertInstanceOf(UserStoppedException.class, d.sink.error,
                "用户先点停止、看门狗后触发时，以用户意图为准");
    }

    @Test
    void 首事件前挂死首帧补刀() throws Exception {
        LlmStreamCancellation c = new LlmStreamCancellation();
        c.setStreamIdleTimeoutMs(200);
        Decorated d = armed(c, "s1");
        // 不喂事件：句柄未捕获，看门狗只能置标记
        assertTrue(waitUntil(() -> d.cancellation.inFlightCount("s1") == 1, 500), "在途登记存在");
        Thread.sleep(600);

        FakeHandle handle = new FakeHandle();
        d.wrapped().onEvent(new ServerSentEvent("message", "x"), new ServerSentEventContext(handle));
        assertTrue(handle.isCancelledFlag(), "首帧到达即拿到句柄补刀掐断");
        assertEquals(0, d.sink.eventCalls, "补刀路径事件不再转发");

        d.wrapped().onClose();
        assertInstanceOf(StreamIdleTimeoutException.class, d.sink.error);
    }

    @Test
    void 掐断后解析器不收口时看门狗驱动终态() throws Exception {
        LlmStreamCancellation c = new LlmStreamCancellation();
        c.setStreamIdleTimeoutMs(200);
        Decorated d = armed(c, "s1");
        d.feedEvent(new FakeHandle());
        // 不模拟解析器终态：cancel 没能关掉流，解析器永远不回调
        assertTrue(waitUntil(() -> d.sink.error != null, AWAIT_MS),
                "掐断一个周期后仍无终态，看门狗必须自己驱动收口，不能等 5 分钟租约");
        assertInstanceOf(StreamIdleTimeoutException.class, d.sink.error);
        assertEquals(0, c.inFlightCount("s1"));
    }

    @Test
    void 收口后看门狗任务取消不泄漏() throws Exception {
        LlmStreamCancellation c = new LlmStreamCancellation();
        c.setStreamIdleTimeoutMs(200);
        Decorated d = armed(c, "s1");
        d.wrapped().onClose();
        assertEquals(0, c.inFlightCount("s1"), "收口后登记表清空");

        Thread.sleep(600);
        assertNull(d.sink.error, "看门狗任务已取消，收口后不得误报");
        assertEquals(1, d.sink.closeCalls);
    }

    // ==================== 测试基建 ====================

    private static boolean waitUntil(java.util.function.BooleanSupplier cond, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) {
                return true;
            }
            Thread.sleep(20);
        }
        return cond.getAsBoolean();
    }

    /** 武装会话 → 经 2 参 execute 发流 → onOpen 触发看门狗登记。 */
    private Decorated armed(LlmStreamCancellation c, String sessionId) {
        c.armCurrent(sessionId);
        FakeHttpClient base = new FakeHttpClient();
        RecordingListener sink = new RecordingListener();
        StopCapableHttpClient client = new StopCapableHttpClient(base, c);
        client.execute(null, sink);
        base.capturedListener.onOpen(SuccessfulHttpResponse.builder()
                .statusCode(200).headers(Map.of()).build());
        return new Decorated(c, base, sink);
    }

    private record Decorated(LlmStreamCancellation cancellation,
                             FakeHttpClient base,
                             RecordingListener sink) {

        void feedEvent(FakeHandle handle) {
            wrapped().onEvent(new ServerSentEvent("message", "x"), new ServerSentEventContext(handle));
        }

        ServerSentEventListener wrapped() {
            return base.capturedListener;
        }
    }

    private static final class FakeHttpClient implements HttpClient {
        ServerSentEventListener capturedListener;

        @Override
        public SuccessfulHttpResponse execute(HttpRequest request) {
            return null;
        }

        @Override
        public void execute(HttpRequest request, ServerSentEventListener listener) {
            this.capturedListener = listener;
        }

        @Override
        public void execute(HttpRequest request,
                            dev.langchain4j.http.client.sse.ServerSentEventParser parser,
                            ServerSentEventListener listener) {
            this.capturedListener = listener;
        }
    }

    private static final class RecordingListener implements ServerSentEventListener {
        volatile int eventCalls;
        volatile int closeCalls;
        volatile Throwable error;

        @Override
        public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
            eventCalls++;
        }

        @Override
        public void onClose() {
            closeCalls++;
        }

        @Override
        public void onError(Throwable error) {
            this.error = error;
        }
    }

    private static final class FakeHandle implements ServerSentEventParsingHandle {
        volatile boolean cancelled;

        @Override
        public void cancel() {
            cancelled = true;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        boolean isCancelledFlag() {
            return cancelled;
        }
    }
}
