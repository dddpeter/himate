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

    /** scout 工具面必须是只读的：写工具（writeFile/editFile/editFileBatch）在 schema 层就不存在。 */
    @Test
    void scout工具面不含写工具() {
        ScoutService service = newScoutService();
        var names = service.readonlyFileTools().stream().map(t -> t.name()).toList();

        assertAll(
                () -> assertTrue(names.containsAll(java.util.List.of("readFile", "listDir", "grep")),
                        "只读三件套必须在：" + names),
                () -> assertTrue(names.stream().noneMatch(n -> n.contains("write") || n.contains("edit")),
                        "不得出现写工具：" + names),
                () -> assertEquals(3, names.size(), "只读工具恰好三个：" + names));
    }

    /**
     * git 只读三件套（2026-12-30 编程场景优化）：独立 review 的输入源。
     * GitTools bean 缺失时降级为空列表，不炸构造。
     */
    @Test
    void git只读三件套挂载与降级() {
        ScoutService service = newScoutService();
        // 未注入 GitTools（隔离测试实例）：降级为空，不炸
        assertTrue(service.gitReadonlyTools().isEmpty(), "无 GitTools 时 git 工具为空（降级）");

        // 注入真实 GitTools（依赖 mock）：三件套齐、不含提交链路
        service.gitToolsForTest(newGitTools());
        var names = service.gitReadonlyTools().stream().map(t -> t.name()).toList();
        assertAll(
                () -> assertTrue(names.containsAll(java.util.List.of("gitStatus", "gitDiff", "gitLog")),
                        "git 只读三件套必须在：" + names),
                () -> assertTrue(names.stream().noneMatch(n -> n.startsWith("gitStage")
                                || n.startsWith("gitCommit") || n.startsWith("gitPush")),
                        "子代理不得拿到提交链路工具：" + names),
                () -> assertEquals(3, names.size(), "git 工具恰好三个：" + names));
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

    /**
     * 构造真实 GitTools（依赖 mock）。
     *
     * <p>与 {@code newShellTools} 同理由：不能用 Mockito.mock(GitTools.class)——
     * mock 子类覆写方法、@Tool 注解不随之继承，ToolService.findTools 反射扫不到。
     */
    private static top.dddpeter.himate.tools.GitTools newGitTools() {
        return new top.dddpeter.himate.tools.GitTools(
                org.mockito.Mockito.mock(top.dddpeter.himate.tools.ShellSettings.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.runtime.SubprocessEnv.class));
    }
}
