package top.dddpeter.himate.config;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 静态资源 404 静默处理：浏览器直连后端端口的 /favicon.ico 兜底请求不应记 ERROR 堆栈。
 */
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void noResourceFoundReturns404Quietly() {
        NoResourceFoundException e = new NoResourceFoundException(HttpMethod.GET, "favicon.ico");
        ResponseEntity<Map<String, String>> resp = handler.notFound(e);
        assertEquals(HttpStatus.NOT_FOUND, resp.getStatusCode());
        assertEquals("资源不存在", resp.getBody().get("error"));
    }
}
