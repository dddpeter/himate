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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真停止·物理掐断链路测试（2026-12-09）：停止指令后「思考还在进行」的根因是
 * langchain4j 模型层丢弃取消句柄、在途 LLM 调用只能余热跑完。本组用例锁死
 * 装饰层接出的官方取消通道：会话归属登记 → cancelStream 关流断连 → 终态
 * 翻译为 UserStoppedException（绝不走正常完成路径，半截回答不落库）。
 */
class LlmStreamCancellationTest {

    // ==================== 归属武装/消费 ====================

    @Test
    void 武装与消费即用即清() {
        LlmStreamCancellation c = new LlmStreamCancellation();
        c.armCurrent("s1");
        assertEquals("s1", c.consumeArmed());
        assertNull(c.consumeArmed(), "消费后必须清空，防池化线程陈旧值串流");
        c.armCurrent(null);
        assertNull(c.consumeArmed(), "无会话上下文（memoryId=null）视作解除归属");
    }

    // ==================== 登记表 ====================

    @Test
    void 取消执行句柄并摘除登记() {
        LlmStreamCancellation c = new LlmStreamCancellation();
        FakeHandle handle = new FakeHandle();
        LlmStreamCancellation.InFlight flight = new LlmStreamCancellation.InFlight();
        flight.bind(handle);
        c.register("s1", flight);
        assertEquals(1, c.inFlightCount("s1"));

        assertEquals(1, c.cancel("s1"));
        assertTrue(handle.cancelled, "句柄 cancel 必须执行（关流断连）");
        assertTrue(flight.isCancelledByUser());
        assertEquals(0, c.inFlightCount("s1"), "取消后同步摘除，迟到终态 deregister 幂等空转");
        assertEquals(0, c.cancel("s1"), "幂等：重复取消空操作");
    }

    @Test
    void 取消不波及无关会话() {
        LlmStreamCancellation c = new LlmStreamCancellation();
        FakeHandle h1 = new FakeHandle();
        FakeHandle h2 = new FakeHandle();
        LlmStreamCancellation.InFlight f1 = new LlmStreamCancellation.InFlight();
        LlmStreamCancellation.InFlight f2 = new LlmStreamCancellation.InFlight();
        f1.bind(h1);
        f2.bind(h2);
        c.register("s1", f1);
        c.register("s2", f2);

        c.cancel("s1");
        assertTrue(h1.cancelled);
        assertFalse(h2.cancelled, "隔壁会话的在途流绝不能被误杀");
        assertEquals(1, c.inFlightCount("s2"));
    }

    @Test
    void 句柄未捕获时仅置标记() {
        LlmStreamCancellation c = new LlmStreamCancellation();
        LlmStreamCancellation.InFlight flight = new LlmStreamCancellation.InFlight();
        c.register("s1", flight);
        assertEquals(0, c.cancel("s1"), "无句柄可断返回 0，取消标记先行置位");
        assertTrue(flight.isCancelledByUser());
    }

    // ==================== HttpClient 装饰器 ====================

    @Test
    void 未武装的监听器不登记取消只包一层归因() {
        LlmStreamCancellation c = new LlmStreamCancellation();
        FakeHttpClient base = new FakeHttpClient();
        StopCapableHttpClient client = new StopCapableHttpClient(base, c);
        RecordingListener raw = new RecordingListener();
        client.execute(null, raw);
        // 归因响应头要跨线程搬运，未归属链路也包一层；但不登记取消、不做叫停翻译，
        // 终态原样送达，维持余热语义
        c.cancel("any-session");
        base.capturedListener.onClose();
        assertEquals(1, raw.closeCalls, "终态原样透传给原监听器");
        assertNull(raw.error, "未归属链路不做叫停翻译");
    }

    @Test
    void 自然流不受影响() {
        LlmStreamCancellation c = new LlmStreamCancellation();
        Decorated d = armed(c, "s1");
        d.feedEvent(new FakeHandle());
        d.wrapped().onClose();

        assertEquals(1, d.sink.closeCalls, "自然收尾照常 onClose");
        assertNull(d.sink.error, "无取消不该有错误");
    }

    @Test
    void 取消后终态翻译为用户停止而非透传错误() {
        LlmStreamCancellation c = new LlmStreamCancellation();
        Decorated d = armed(c, "s1");
        d.feedEvent(new FakeHandle());
        c.cancel("s1");

        // 关流断连后解析器的典型表现：IOException onError，随后可能再补一次 onClose
        d.wrapped().onError(new IOException("stream closed"));
        d.wrapped().onClose();

        assertInstanceOf(UserStoppedException.class, d.sink.error,
                "取消引发的错误必须翻译成 UserStoppedException，走 onError 专路（INTERRUPTED+放锁）");
        assertEquals(0, d.sink.closeCalls, "取消路径不得走正常完成——半截回答会被当完整轮落库");
        assertEquals(1, d.sink.errorCalls, "终态一次性守卫：解析器先 onError 再补 onClose 只到一次");
    }

    @Test
    void 取消后提前onClose同样翻译() {
        LlmStreamCancellation c = new LlmStreamCancellation();
        Decorated d = armed(c, "s1");
        d.feedEvent(new FakeHandle());
        c.cancel("s1");

        d.wrapped().onClose();
        assertInstanceOf(UserStoppedException.class, d.sink.error,
                "解析循环检查 isCancelled 后的提前 onClose 等价翻译，不得当自然收尾");
    }

    @Test
    void 叫停落在首事件前时首帧补刀() {
        LlmStreamCancellation c = new LlmStreamCancellation();
        Decorated d = armed(c, "s1");
        assertEquals(1, c.inFlightCount("s1"), "execute 期即登记——连接建立后的思考窗口内就够得着叫停");
        // 取消发生在「连接已建、首个事件未到」的窗口：句柄尚未捕获，标记先行
        c.cancel("s1");

        FakeHandle handle = new FakeHandle();
        d.feedEvent(handle);
        assertTrue(handle.cancelled, "首帧到达即拿到句柄补刀掐断，不必等模型吐出内容");
        assertEquals(0, d.sink.eventCalls, "补刀路径事件不再转发");

        d.wrapped().onClose();
        assertInstanceOf(UserStoppedException.class, d.sink.error);
    }

    // ==================== 测试基建 ====================

    /** 武装会话 → 经 2 参 execute 发流（与 open-ai 模块一致）→ 持有底层/包装/原始三方引用。 */
    private Decorated armed(LlmStreamCancellation c, String sessionId) {
        c.armCurrent(sessionId);
        FakeHttpClient base = new FakeHttpClient();
        RecordingListener sink = new RecordingListener();
        StopCapableHttpClient client = new StopCapableHttpClient(base, c);
        client.execute(null, sink);
        return new Decorated(c, base, sink);
    }

    private record Decorated(LlmStreamCancellation cancellation,
                             FakeHttpClient base,
                             RecordingListener sink) {

        /** 递一个事件给包装层（模拟解析器逐事件回调，携带含取消句柄的 context）。 */
        void feedEvent(FakeHandle handle) {
            wrapped().onEvent(new ServerSentEvent("message", "x"), new ServerSentEventContext(handle));
        }

        /** 装饰层实际登记进底层客户端的监听器（FakeHttpClient 捕获的包装实例）。 */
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
        int eventCalls;
        int closeCalls;
        int errorCalls;
        Throwable error;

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
            errorCalls++;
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
    }
}
