package top.dddpeter.himate.service;

import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;
import top.dddpeter.himate.memory.AutoCompactingChatMemory;
import top.dddpeter.himate.model.ModelProfile;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    // ===== 终答用量落地：占用=最后一跳、成本不翻倍 =====
    // 实证（session 1798017885481-usxa6v）：35 跳回合终答 tokenUsage=2,628,061 是各跳累加，
    // 末跳真实 input 仅 129,745——当「最后一跳」写展示锚会显示 2.0M/1.0M 假超窗；
    // turnCumulative 再整额累加得 5,159,275 ≈ 真实 2,644,913×2。

    private static TokenUsage usage(long input, long output) {
        return new TokenUsage((int) input, (int) output);
    }

    @Test
    void 单跳回合终答全额计入成本() {
        // 纯聊天（无工具轮）：onIntermediateResponse 不触发，终答就是唯一一跳，全额计入
        assertEquals(150L, HiMateService.finalUsageDelta(usage(100, 50), 1, 0L));
    }

    @Test
    void 多跳回合终答只补差额不翻倍() {
        // 35 跳回合：前 34 跳已累加 2,500,000，终答聚合值 2,644,913 → 只补最后一跳 144,913
        assertEquals(144_913L, HiMateService.finalUsageDelta(usage(2_600_000, 44_913), 35, 2_500_000L));
    }

    @Test
    void 多跳回合已累加不少于终答时不加() {
        // 网关聚合口径差异/已累加偏大：宁少勿多，绝不负数、绝不翻倍
        assertEquals(0L, HiMateService.finalUsageDelta(usage(100, 50), 5, 150L));
        assertEquals(0L, HiMateService.finalUsageDelta(usage(100, 50), 5, 999L));
    }

    @Test
    void 网关不回用量时不累加() {
        assertEquals(0L, HiMateService.finalUsageDelta(null, 1, 0L));
        assertEquals(0L, HiMateService.finalUsageDelta(null, 35, 1_000L));
    }

    @Test
    void 多跳回合终答不刷展示锚() {
        // 这是 2.0M/1.0M 假超窗的直接原因：35 跳回合终答 2.6M 被当「最后一跳」写进展示锚
        assertTrue(HiMateService.finalUsageRefreshesAnchor(1), "单跳回合：终答即唯一一跳，必须刷锚");
        assertFalse(HiMateService.finalUsageRefreshesAnchor(35), "多跳回合：终答是累加值，禁止刷锚");
        assertFalse(HiMateService.finalUsageRefreshesAnchor(2));
    }

    @Test
    void 回合累计经roundTracker不翻倍() {
        // 端到端钉住 turnCumulativeTokens 口径：模拟 3 跳回合（前两跳经 addTokens，终答走 applyFinalUsage）
        top.dddpeter.himate.service.AgentRoundTracker tracker = new top.dddpeter.himate.service.AgentRoundTracker();
        String sid = "s1";
        tracker.register(sid, n -> {});
        tracker.addTokens(sid, 1_000L);
        tracker.addTokens(sid, 1_200L);
        long delta = HiMateService.finalUsageDelta(usage(2_400, 100), 3, tracker.turnTokens(sid));
        if (delta > 0) {
            tracker.addTokens(sid, delta);
        }
        // 真实成本 = 三跳 input+output = 2,500；翻倍口径会得到 2,200 + 2,500 = 4,700
        assertEquals(2_500L, tracker.turnTokens(sid));
    }
}
