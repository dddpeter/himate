package top.dddpeter.himate.llm;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class LlmResponseHeadersTest {

    @Test
    void capturesTraceAndRequestIdsCaseInsensitively() {
        LlmResponseHeaders.capture(Map.of("X-Trace-Id", List.of(" t-1 "),
                "x-request-id", List.of("r-1")));
        assertArrayEquals(new String[]{"t-1", "r-1"}, LlmResponseHeaders.take());
    }

    @Test
    void takeClearsSoNextCallSeesNothing() {
        LlmResponseHeaders.capture(Map.of("request-id", List.of("r-2")));
        LlmResponseHeaders.take();
        assertNull(LlmResponseHeaders.take());
    }

    @Test
    void emptyOrNullHeadersCaptureNothing() {
        LlmResponseHeaders.capture(null);
        LlmResponseHeaders.capture(Map.of());
        assertNull(LlmResponseHeaders.take());
    }

    @Test
    void deepseekFallbackNamesAreHonoured() {
        LlmResponseHeaders.capture(Map.of("x-deepseek-request-id", List.of("ds-9")));
        assertArrayEquals(new String[]{null, "ds-9"}, LlmResponseHeaders.take());
    }
}
