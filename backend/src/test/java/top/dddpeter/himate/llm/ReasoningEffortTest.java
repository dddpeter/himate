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

    /** MiniMax M3.1 Flash：思考关不掉（错误码 2013），none/minimal 映射为 low；其余档透传。 */
    @Test
    void minimaxM31FlashNoneAndMinimalDegradeToLow() {
        assertEquals("low", ReasoningEffort.forModel("none", "MiniMax-M3.1-Flash"));
        assertEquals("low", ReasoningEffort.forModel("none", "minimax-m3.1-flash-preview"));
        assertEquals("low", ReasoningEffort.forModel("none", "gw/minimax-m3.1-flash"));
        assertEquals("low", ReasoningEffort.forModel("minimal", "MiniMax-M3.1-Flash"));
    }

    /** MiniMax M3.1 Flash：low~high 有效档透传。 */
    @Test
    void minimaxM31FlashValidEffortsPassThrough() {
        assertEquals("low", ReasoningEffort.forModel("low", "minimax-m3.1-flash"));
        assertEquals("medium", ReasoningEffort.forModel("medium", "minimax-m3.1-flash"));
        assertEquals("high", ReasoningEffort.forModel("high", "minimax-m3.1-flash"));
    }

    /** MiniMax M3 及非 MiniMax 模型不受影响——M3 支持关闭思考，none 不该被改写。 */
    @Test
    void minimaxM3AndOtherModelsUnaffected() {
        assertEquals("none", ReasoningEffort.forModel("none", "MiniMax-M3"));
        assertEquals("none", ReasoningEffort.forModel("none", "minimax-m2.5"));
        assertEquals("minimal", ReasoningEffort.forModel("minimal", "gpt-5.2"));
        assertEquals("high", ReasoningEffort.forModel("high", "minimax-m3.1-flash"));
    }

    /** P2-2 扩展：GLM 5.3 及以上无关闭档，none 降级为 low；5.2 及更早认 none，透传。 */
    @Test
    void glm53AndAboveNoneDegradesToLow() {
        assertEquals("low", ReasoningEffort.forModel("none", "glm-5.3"));
        assertEquals("low", ReasoningEffort.forModel("none", "GLM-5.3-Flash"));
        assertEquals("low", ReasoningEffort.forModel("none", "trae-cn/glm-5.3-flash"));
        assertEquals("low", ReasoningEffort.forModel("none", "glm-5.4"), "后续版本一并覆盖");
        assertEquals("low", ReasoningEffort.forModel("none", "glm-6"), "大版本升级也命中");
        assertEquals("none", ReasoningEffort.forModel("none", "glm-5.2"), "5.2 认 none，透传");
        assertEquals("none", ReasoningEffort.forModel("none", "glm4"), "旧版本透传");
        assertEquals("high", ReasoningEffort.forModel("high", "glm-5.3"), "非 none 档透传");
        assertEquals("none", ReasoningEffort.forModel("none", "glm"), "无版本号不误伤");
    }
}
