package top.dddpeter.himate.service;

import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;
import top.dddpeter.himate.memory.AutoCompactingChatMemory;
import top.dddpeter.himate.model.ModelProfile;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * usage 载荷窗口口径（PLAN-CONTEXT-RING-OVER-100）：档案窗口缺失/非正时必须下发
 * 压缩兜底窗口 FALLBACK_CONTEXT_WINDOW（与 AutoCompactingChatMemory 同源），
 * 有窗口档案带原值——前端 ContextRing 分母不再拍脑袋，占用显示不再假超 100%。
 */
class HiMateServiceUsagePayloadTest {

    private static ChatResponse resp() {
        return ChatResponse.builder()
                .modelName("test-model")
                .aiMessage(dev.langchain4j.data.message.AiMessage.from("ok"))
                .tokenUsage(new TokenUsage(100, 50))
                .build();
    }

    @Test
    void 档案无窗口时下发压缩兜底窗口() {
        ModelProfile profile = new ModelProfile();
        profile.setModel("test-model");
        Map<String, Object> payload = HiMateService.usagePayload(
                new HiMateService.ProfileRef("p1", profile), resp(), 0, 0, 0L, null);
        assertEquals(AutoCompactingChatMemory.FALLBACK_CONTEXT_WINDOW, payload.get("contextWindow"));
    }

    @Test
    void 零值与负值窗口同样兜底() {
        ModelProfile zero = new ModelProfile();
        zero.setContextWindow(0L);
        Map<String, Object> zeroPayload = HiMateService.usagePayload(
                new HiMateService.ProfileRef("p1", zero), resp(), 0, 0, 0L, null);
        assertEquals(AutoCompactingChatMemory.FALLBACK_CONTEXT_WINDOW, zeroPayload.get("contextWindow"));

        ModelProfile neg = new ModelProfile();
        neg.setContextWindow(-5L);
        Map<String, Object> negPayload = HiMateService.usagePayload(
                new HiMateService.ProfileRef("p1", neg), resp(), 0, 0, 0L, null);
        assertEquals(AutoCompactingChatMemory.FALLBACK_CONTEXT_WINDOW, negPayload.get("contextWindow"));
    }

    @Test
    void 有窗口档案带原值() {
        ModelProfile profile = new ModelProfile();
        profile.setContextWindow(131072L);
        Map<String, Object> payload = HiMateService.usagePayload(
                new HiMateService.ProfileRef("p1", profile), resp(), 0, 0, 0L, null);
        assertEquals(131072L, payload.get("contextWindow"));
    }

    @Test
    void 无档案时也兜底() {
        Map<String, Object> payload = HiMateService.usagePayload(
                new HiMateService.ProfileRef("p1", null), resp(), 0, 0, 0L, null);
        assertEquals(AutoCompactingChatMemory.FALLBACK_CONTEXT_WINDOW, payload.get("contextWindow"));
        // model 口径：resp.modelName() 优先，缺档案才回落（顺带钉住）
        assertEquals("test-model", payload.get("model"));
    }

    @Test
    void 窗口下发不依赖终答usage是否存在() {
        // 网关不回 usage（tokenUsage null）时窗口仍必须在——否则前端连分母都拿不到
        ChatResponse noUsage = ChatResponse.builder()
                .modelName("test-model")
                .aiMessage(dev.langchain4j.data.message.AiMessage.from("ok"))
                .build();
        ModelProfile profile = new ModelProfile();
        Map<String, Object> payload = HiMateService.usagePayload(
                new HiMateService.ProfileRef("p1", profile), noUsage, 0, 0, 0L, null);
        assertEquals(AutoCompactingChatMemory.FALLBACK_CONTEXT_WINDOW, payload.get("contextWindow"));
        assertTrue(payload.containsKey("model"));
    }
}
