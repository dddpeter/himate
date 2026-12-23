package top.dddpeter.himate.llm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreamErrorClassifierTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "429 Too Many Requests|RATE_LIMIT",
            "rate limit exceeded, please retry later|RATE_LIMIT",
            "content_filter: 输出被安全策略拦截|CONTENT_REFUSED",
            "empty response from upstream|EMPTY_RESPONSE",
            "Error code: 401 - invalid api key|AUTH",
            "Error code: 402 - insufficient quota|QUOTA",
            "Error code: 500 - internal server error|SERVER",
            "Error code: 503 - service unavailable|SERVER",
            "invalid tool arguments: expected JSON object|INVALID_TOOL_ARGUMENTS",
            "context_length_exceeded: maximum context length is 131072|CONTEXT_WINDOW_EXCEEDED",
            "Error code: 1214 - messages 参数非法|INVALID_REQUEST"
    })
    void 按消息特征分类(String msg, String expected) {
        assertEquals(StreamErrorClassifier.Code.valueOf(expected),
                StreamErrorClassifier.classify(new RuntimeException(msg)));
    }

    @Test
    void 超时按类型名归TRANSPORT() {
        assertEquals(StreamErrorClassifier.Code.TRANSPORT,
                StreamErrorClassifier.classify(new HttpTimeoutException("request timed out")));
        assertEquals(StreamErrorClassifier.Code.TRANSPORT,
                StreamErrorClassifier.classify(new SocketTimeoutException("Read timed out")));
    }

    @Test
    void 沿cause链找特征() {
        RuntimeException wrapped = new RuntimeException("wrapper",
                new RuntimeException("\"code\":429 {\"message\":\"Too Many Requests\"}"));
        assertEquals(StreamErrorClassifier.Code.RATE_LIMIT, StreamErrorClassifier.classify(wrapped));
    }

    @Test
    void 无特征归UNKNOWN() {
        assertEquals(StreamErrorClassifier.Code.UNKNOWN,
                StreamErrorClassifier.classify(new RuntimeException("something odd")));
    }

    @Test
    void 内容拒绝与凭证类不重试() {
        assertFalse(StreamErrorClassifier.retryable(StreamErrorClassifier.Code.CONTENT_REFUSED));
        assertFalse(StreamErrorClassifier.retryable(StreamErrorClassifier.Code.AUTH));
        assertFalse(StreamErrorClassifier.retryable(StreamErrorClassifier.Code.QUOTA));
        assertFalse(StreamErrorClassifier.retryable(StreamErrorClassifier.Code.INVALID_TOOL_ARGUMENTS));
    }

    @Test
    void 限流与空响应与瞬态可重试() {
        assertTrue(StreamErrorClassifier.retryable(StreamErrorClassifier.Code.RATE_LIMIT));
        assertTrue(StreamErrorClassifier.retryable(StreamErrorClassifier.Code.EMPTY_RESPONSE));
        assertTrue(StreamErrorClassifier.retryable(StreamErrorClassifier.Code.TRANSPORT));
    }
}
