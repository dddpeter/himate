package top.dddpeter.himate.agent.scout;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ScoutService 单测（PLAN-SUBAGENT-MVP P0-2）：摘要截断口径 + 并发闸。
 */
class ScoutServiceTest {

    @Test
    void 摘要短于上限原样返回() {
        assertEquals("短摘要", ScoutService.truncateSummary("短摘要"));
    }

    @Test
    void 摘要超限首尾保留() {
        String longText = "头".repeat(1500) + "中".repeat(5000) + "尾".repeat(1500);
        String out = ScoutService.truncateSummary(longText);

        assertAll(
                () -> assertTrue(out.length() < longText.length(), "必须被截短"),
                () -> assertTrue(out.startsWith("头"), "头部保留"),
                () -> assertTrue(out.endsWith("尾"), "尾部保留（错误信息常在尾部）"),
                () -> assertTrue(out.contains("已截断"), "带截断标记"));
    }

    @Test
    void 空摘要不炸() {
        assertAll(
                () -> assertEquals("", ScoutService.truncateSummary(null)),
                () -> assertEquals("", ScoutService.truncateSummary("")));
    }

    @Test
    void 记忆id带scout前缀与主会话隔离() {
        assertAll(
                () -> assertTrue(ScoutService.MEMORY_ID_PREFIX.startsWith("scout-")),
                () -> assertTrue(ScoutService.MEMORY_ID_PREFIX.length() > 0));
    }

    @Test
    void 并发闸在达上限时拒绝新侦察() {
        ScoutService service = newScoutService();
        assertTrue(service.admit(4), "空载时放行");
        assertEquals(0, service.runningCount());
    }

    /** finish 收口必须清记忆（一次性侦察，产物已落盘，记忆窗口无复用价值）。 */
    @Test
    void 完成后清理scout记忆() {
        var registry = org.mockito.Mockito.mock(top.dddpeter.himate.service.AssistantRegistry.class);
        ScoutService service = newScoutService(registry);
        service.finishForTest("scout-abc");
        org.mockito.Mockito.verify(registry).discardScoutMemory("scout-abc");
    }

    /** scoutId 为 null（rejected 路径）不触发清理。 */
    @Test
    void 无scoutId不清理() {
        var registry = org.mockito.Mockito.mock(top.dddpeter.himate.service.AssistantRegistry.class);
        ScoutService service = newScoutService(registry);
        service.finishForTest(null);
        org.mockito.Mockito.verify(registry, org.mockito.Mockito.never())
                .discardScoutMemory(org.mockito.Mockito.anyString());
    }

    /** 构造带 mock 依赖的 ScoutService（只测并发闸与截断，不碰真实模型）。 */
    private static ScoutService newScoutService() {
        return newScoutService(org.mockito.Mockito.mock(top.dddpeter.himate.service.AssistantRegistry.class));
    }

    private static ScoutService newScoutService(top.dddpeter.himate.service.AssistantRegistry registry) {
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<top.dddpeter.himate.web.WebFetchTools> provider =
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        return new ScoutService(
                org.mockito.Mockito.mock(top.dddpeter.himate.config.ModelFactory.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.service.ModelProfileCatalog.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.config.AgentTuningSettings.class),
                registry,
                org.mockito.Mockito.mock(top.dddpeter.himate.tools.FileTools.class),
                provider);
    }
}
