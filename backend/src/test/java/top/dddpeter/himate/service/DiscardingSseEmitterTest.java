package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import top.dddpeter.himate.model.SseEvent;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

/** DiscardingSseEmitter 单测（PLAN-FEISHU-STREAMING-CARD §3.3）：全吸收语义，零抛出零驻留。 */
class DiscardingSseEmitterTest {

    @Test
    void send与complete全部吞掉不抛() {
        DiscardingSseEmitter emitter = new DiscardingSseEmitter();
        assertDoesNotThrow(() -> {
            emitter.send("plain");
            emitter.send(SseEvent.text("一段正文"));
            emitter.send(SseEvent.toolCall("id-1", "webSearch", "{}", 1));
            emitter.send(SseEvent.error("出错了", "UPSTREAM_FAIL"));
            emitter.complete();
            emitter.completeWithError(new RuntimeException("x"));
            emitter.complete(); // 重复 complete 也不抛
        });
    }

    @Test
    void 是SseEmitter子类可被hub当订阅者() {
        SseEmitter emitter = new DiscardingSseEmitter();
        assertDoesNotThrow(() -> emitter.send(SseEvent.text("hub 视角")));
    }
}
