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

    /** P2-2：DeepSeek（模型名含 deepseek）不支持 none 档，降级为不发送。 */
    @Test
    void deepseekModelNoneDegradesToUnset() {
        assertNull(ReasoningEffort.forModel("none", "deepseek-chat"));
        assertNull(ReasoningEffort.forModel("none", "DeepSeek-V4-Pro"));
        assertNull(ReasoningEffort.forModel("none", "group/deepseek-r1"));
    }

    /** DeepSeek 其余档位官方自行归一（minimal→low、medium→high），透传即可。 */
    @Test
    void deepseekModelOtherEffortsPassThrough() {
        assertEquals("low", ReasoningEffort.forModel("low", "deepseek-chat"));
        assertEquals("medium", ReasoningEffort.forModel("medium", "deepseek-chat"));
        assertEquals("minimal", ReasoningEffort.forModel("minimal", "deepseek-chat"));
        assertEquals("high", ReasoningEffort.forModel("high", "deepseek-chat"));
    }

    /** 非 DeepSeek 模型（含模型名缺失）不受影响。 */
    @Test
    void nonDeepseekModelUnaffected() {
        assertEquals("none", ReasoningEffort.forModel("none", "gpt-5.2"));
        assertEquals("none", ReasoningEffort.forModel("none", null));
        assertNull(ReasoningEffort.forModel(null, "deepseek-chat"));
        assertEquals("high", ReasoningEffort.forModel("high", "claude-sonnet-4-5"));
    }
}
