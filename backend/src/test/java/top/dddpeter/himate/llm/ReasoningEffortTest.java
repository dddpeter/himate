package top.dddpeter.himate.llm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** 推理强度档位校验：非法值一律按未设置处理，避免未知档位被上游拒绝。 */
class ReasoningEffortTest {

    @Test
    void validEffortNormalizedToLowercase() {
        assertEquals("low", ReasoningEffort.sanitize("low"));
        assertEquals("high", ReasoningEffort.sanitize("HIGH"));
        assertEquals("minimal", ReasoningEffort.sanitize(" Minimal "));
        assertEquals("medium", ReasoningEffort.sanitize("Medium"));
    }

    @Test
    void invalidEffortReturnsNull() {
        assertNull(ReasoningEffort.sanitize(null));
        assertNull(ReasoningEffort.sanitize(""));
        assertNull(ReasoningEffort.sanitize("  "));
        assertNull(ReasoningEffort.sanitize("ultra"));
        assertNull(ReasoningEffort.sanitize("中"));
    }
}
