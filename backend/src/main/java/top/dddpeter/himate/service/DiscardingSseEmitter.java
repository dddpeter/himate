package top.dddpeter.himate.service;

import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 全吸收型 SseEmitter（PLAN-FEISHU-STREAMING-CARD §3.3）：渠道流式回合复用
 * {@link HiMateService#chatStream} 的完整管线，但不接任何 HTTP 响应——所有 send
 * 与 complete 都空实现，事件零内存驻留（绕开 ResponseBodyEmitter 的
 * earlySendAttempts 缓存），本地 SSE 订阅者不受影响。
 *
 * <p>覆写清单依据 Spring 6.2.1 字节码：hub 广播与 SseEvent 全走 public
 * {@code send(SseEventBuilder)}，加上 {@code send(Object)} / {@code send(Object, MediaType)}
 * 即覆盖全部入口；包私有的 {@code send(Set)} 无法也不需要覆写。
 */
final class DiscardingSseEmitter extends SseEmitter {

    DiscardingSseEmitter() {
        super(0L);
    }

    @Override
    public void send(Object object) {
        // 吞掉：渠道链路无 HTTP 响应可写
    }

    @Override
    public void send(Object object, MediaType mediaType) {
        // 吞掉：渠道链路无 HTTP 响应可写
    }

    @Override
    public void send(SseEventBuilder builder) {
        // 吞掉：hub 广播与 SseEvent 均走此入口
    }

    @Override
    public void complete() {
        // 吞掉：无响应可完成
    }

    @Override
    public void completeWithError(Throwable t) {
        // 吞掉：无响应可完成
    }
}
