package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 流异常收尾口径：错误事件送达前端后必须 {@code complete()}，不许 {@code completeWithError}。
 *
 * <p>回归背景（2026-12-30 日志）：原先两处 catch 都无条件 {@code completeWithError(e)}，
 * 异常抛回 DispatcherServlet 后，Spring 往 {@code text/event-stream} 响应写 JSON 错误体失败，
 * 每次失败回合白刷一段 {@code HttpMessageNotWritableException} +「未处理异常」堆栈。
 */
class HiMateServiceStreamErrorFinishTest {

    /** 记录实际调用了哪个收尾方法，并可按需让 send 抛异常。 */
    private static final class RecordingEmitter extends SseEmitter {

        private final boolean sendFails;
        private int sendCount;
        private boolean completed;
        private boolean completedWithError;

        RecordingEmitter(boolean sendFails) {
            super(0L);
            this.sendFails = sendFails;
        }

        @Override
        public void send(Object object) {
            failIfConfigured();
        }

        @Override
        public void send(Object object, MediaType mediaType) {
            failIfConfigured();
        }

        @Override
        public void send(SseEventBuilder builder) {
            failIfConfigured();
        }

        private void failIfConfigured() {
            sendCount++;
            if (sendFails) {
                throw new IllegalStateException("连接已断开");
            }
        }

        @Override
        public void complete() {
            completed = true;
        }

        @Override
        public void completeWithError(Throwable t) {
            completedWithError = true;
        }
    }

    /** 正常路径：error 事件送达 → 走 complete()，不触发容器级错误收尾。 */
    @Test
    void errorEventSentThenComplete() {
        RecordingEmitter emitter = new RecordingEmitter(false);
        HiMateService.finishStreamWithError(emitter, new IllegalStateException("上游挂了"));
        assertEquals(1, emitter.sendCount, "必须把 error 事件推给前端");
        assertTrue(emitter.completed, "错误事件送达后应 complete()");
        assertFalse(emitter.completedWithError, "不得再走 completeWithError，否则容器刷 500 堆栈");
    }

    /** 兜底路径：连接已坏、事件发不出去时才退回 completeWithError。 */
    @Test
    void sendFailureFallsBackToCompleteWithError() {
        RecordingEmitter emitter = new RecordingEmitter(true);
        HiMateService.finishStreamWithError(emitter, new IllegalStateException("上游挂了"));
        assertFalse(emitter.completed, "事件没送达不算正常收尾");
        assertTrue(emitter.completedWithError, "连接坏了必须交给容器按失败收尾");
    }

    /** 异常无 message 时用类名兜底，前端不会收到空白错误。 */
    @Test
    void nullMessageFallsBackToClassName() {
        RecordingEmitter emitter = new RecordingEmitter(false);
        HiMateService.finishStreamWithError(emitter, new IllegalStateException());
        assertEquals(1, emitter.sendCount);
        assertTrue(emitter.completed);
    }
}
