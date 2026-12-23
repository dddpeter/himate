package top.dddpeter.himate.llm;

import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 归因头跨线程传递的回归测试（P1-2 缺陷修复）。
 *
 * <p>缺陷：JDK HttpClient 的 sendAsync 完成回调（langchain4j 在此调 onOpen）与 SSE 事件
 * 回调线程不同，导致 onOpen 里 {@code ThreadLocal.set} 的归因对在 listener 线程永远读不到，
 * 流式调用的 trace_id/request_id 恒为 null。本测试让 onOpen 跑在独立线程，复现该错位。
 */
class StopCapableHttpClientAttributionTest {

    private static SuccessfulHttpResponse responseWithHeaders(Map<String, List<String>> headers) {
        return SuccessfulHttpResponse.builder()
                .statusCode(200)
                .headers(headers)
                .body("")
                .build();
    }

    private static Map<String, List<String>> attributionHeaders() {
        return Map.of("x-ds-trace-id", List.of("trace-abc"),
                "x-ds-request-id", List.of("req-xyz"));
    }

    /** 捕获底层收到的包装 listener。 */
    private static final class CapturingClient implements HttpClient {
        ServerSentEventListener captured;

        @Override
        public SuccessfulHttpResponse execute(HttpRequest request) {
            return null;
        }

        @Override
        public void execute(HttpRequest request, ServerSentEventListener listener) {
            this.captured = listener;
        }

        @Override
        public void execute(HttpRequest request,
                            dev.langchain4j.http.client.sse.ServerSentEventParser parser,
                            ServerSentEventListener listener) {
            this.captured = listener;
        }
    }

    /** 有归属路径（armed）：onOpen 在别的线程跑，事件回调线程仍要能读到归因对。 */
    @Test
    void attributionSurvivesCrossThreadOnOpen() throws Exception {
        LlmStreamCancellation cancellation = new LlmStreamCancellation();
        CapturingClient base = new CapturingClient();
        StopCapableHttpClient client = new StopCapableHttpClient(base, cancellation);
        cancellation.armCurrent("sess-1");
        client.execute(null, new ServerSentEventListener() {
            @Override
            public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
            }

            @Override
            public void onClose() {
            }

            @Override
            public void onError(Throwable error) {
            }
        });

        ServerSentEventListener wrapped = base.captured;
        assertNotNull(wrapped);

        // onOpen 跑在独立线程（复现 sendAsync 完成线程 ≠ SSE 事件线程）
        CountDownLatch done = new CountDownLatch(1);
        Thread opener = new Thread(() -> {
            wrapped.onOpen(responseWithHeaders(attributionHeaders()));
            done.countDown();
        });
        opener.start();
        assertTrue(done.await(5, TimeUnit.SECONDS));

        // 当前线程（模拟 SSE 事件回调线程）读归因对
        wrapped.onEvent(new ServerSentEvent("message", "x"), null);

        String[] pair = LlmResponseHeaders.take();
        assertNotNull(pair, "跨线程后归因对必须仍能在事件回调线程读到");
        assertEquals("trace-abc", pair[0]);
        assertEquals("req-xyz", pair[1]);
    }

    /** 无归属路径（未 armed）：仍要捕获归因头，否则自愈/媒体链路 trace_id 恒 null。 */
    @Test
    void attributionCapturedWithoutSessionOwnership() {
        LlmStreamCancellation cancellation = new LlmStreamCancellation();
        CapturingClient base = new CapturingClient();
        StopCapableHttpClient client = new StopCapableHttpClient(base, cancellation);
        client.execute(null, new ServerSentEventListener() {
            @Override
            public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
            }

            @Override
            public void onClose() {
            }

            @Override
            public void onError(Throwable error) {
            }
        });

        ServerSentEventListener wrapped = base.captured;
        assertNotNull(wrapped);
        wrapped.onOpen(responseWithHeaders(attributionHeaders()));
        wrapped.onEvent(new ServerSentEvent("message", "x"), null);

        String[] pair = LlmResponseHeaders.take();
        assertNotNull(pair);
        assertEquals("trace-abc", pair[0]);
        assertEquals("req-xyz", pair[1]);
    }

    /** 终态回调（无事件直接结束）也要发布归因对——否则空响应流同样丢归因。 */
    @Test
    void attributionPublishedOnCloseWithoutEvent() {
        LlmStreamCancellation cancellation = new LlmStreamCancellation();
        CapturingClient base = new CapturingClient();
        StopCapableHttpClient client = new StopCapableHttpClient(base, cancellation);
        client.execute(null, new ServerSentEventListener() {
            @Override
            public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
            }

            @Override
            public void onClose() {
            }

            @Override
            public void onError(Throwable error) {
            }
        });

        ServerSentEventListener wrapped = base.captured;
        wrapped.onOpen(responseWithHeaders(attributionHeaders()));
        wrapped.onClose();

        String[] pair = LlmResponseHeaders.take();
        assertNotNull(pair);
        assertEquals("trace-abc", pair[0]);
    }

    /** 读走即清：不应残留到后续无关调用。 */
    @Test
    void takeIsClearedAfterRead() {
        LlmResponseHeaders.publish(new String[]{"t", "r"});
        assertNotNull(LlmResponseHeaders.take());
        assertNull(LlmResponseHeaders.take());
    }
}
