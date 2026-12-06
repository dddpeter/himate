package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 瞬态流式故障判定：超时/断连一类「重试有意义」的错误走自动续跑，不弹死错误卡。 */
class TransientStreamErrorTest {

    @Test
    void 超时与断连类异常判定为瞬态() {
        assertTrue(HiMateService.isTransientStreamError(
                new dev.langchain4j.exception.TimeoutException("request timed out")));
        assertTrue(HiMateService.isTransientStreamError(
                new RuntimeException(new java.net.http.HttpTimeoutException("request timed out"))));
        assertTrue(HiMateService.isTransientStreamError(new java.net.ConnectException("Connection refused")));
        assertTrue(HiMateService.isTransientStreamError(new IOException("Connection reset by peer")));
        assertTrue(HiMateService.isTransientStreamError(new IOException("Broken pipe")));
    }

    @Test
    void 消息携带超时或限流标记也判定为瞬态() {
        assertTrue(HiMateService.isTransientStreamError(new RuntimeException("HTTP 429 too many requests")));
        assertTrue(HiMateService.isTransientStreamError(
                new RuntimeException("{\"error\":{\"code\":503,\"message\":\"upstream unavailable\"}}")));
    }

    @Test
    void 参数错误与普通业务异常不算瞬态() {
        assertFalse(HiMateService.isTransientStreamError(
                new IllegalArgumentException("messages 参数非法")));
        assertFalse(HiMateService.isTransientStreamError(new RuntimeException("something else")));
        assertFalse(HiMateService.isTransientStreamError(null), "空值不误判");
    }
}
