package top.dddpeter.himate.agent.scout;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 可写子代理档位单测（PLAN-WRITABLE-SUBAGENT）。
 *
 * <p>覆盖三件最要紧的事：
 * <ol>
 *   <li><b>工具面</b>：可写档有写工具与命令工具，只读档没有——两档不能串味；</li>
 *   <li><b>档位判定</b>：subagent_type 只有可写档那几个值才给写能力，
 *       未知类型一律回落只读（默认最保守）；</li>
 *   <li><b>闸门参数</b>：并发 3 路 / 超时 500s（2026-12-25 师兄拍板）。</li>
 * </ol>
 */
class WorkerTierTest {

    // ==================== 工具面 ====================

    /** 可写档工具面必须含写文件三件套与命令三件套。 */
    @Test
    void 可写档工具面含写工具与命令工具() {
        ScoutService service = newScoutService();
        // 单测直接 new，不经 Spring 容器——命令工具要手动注入（生产走字段注入）。
        // 用真实 ShellTools 实例：Mockito mock 的子类会覆写方法，@Tool 注解不随之继承，
        // ToolService.findTools 反射扫不到 —— mock 出来的工具面会是空的。
        service.shellToolsForTest(newShellTools());
        var fileNames = service.writableFileTools().stream().map(t -> t.name()).toList();
        var shellNames = service.writableShellTools().stream().map(t -> t.name()).toList();

        assertAll(
                () -> assertTrue(fileNames.containsAll(
                                java.util.List.of("readFile", "listDir", "grep",
                                        "writeFile", "editFile", "editFileBatch")),
                        "可写档应有读写全套：" + fileNames),
                () -> assertTrue(shellNames.containsAll(
                                java.util.List.of("executeCommand", "executeCommandBackground", "checkJob")),
                        "可写档应有命令三件套：" + shellNames));
    }

    /** 可写档也挂 git 只读三件套（自验时看自己刚改的 diff），且不含提交链路。 */
    @Test
    void 可写档git只读三件套挂载() {
        ScoutService service = newScoutService();
        service.gitToolsForTest(newGitTools());
        var names = service.gitReadonlyTools().stream().map(t -> t.name()).toList();

        assertAll(
                () -> assertTrue(names.containsAll(java.util.List.of("gitStatus", "gitDiff", "gitLog")),
                        "可写档应有 git 只读三件套：" + names),
                () -> assertTrue(names.stream().noneMatch(n -> n.startsWith("gitStage")
                                || n.startsWith("gitCommit") || n.startsWith("gitPush")),
                        "可写档不得拿到提交链路工具：" + names));
    }

    /** ShellTools bean 缺失时可写档降级（仍能改文件，只是不能跑命令）——不得炸。 */
    @Test
    void 缺命令工具时降级不炸() {
        ScoutService service = newScoutService();
        assertTrue(service.writableShellTools().isEmpty(), "无 ShellTools 时命令工具为空");
        assertFalse(service.writableFileTools().isEmpty(), "写文件工具仍应可用");
    }

    /** 只读档工具面仍然只有三个读工具——可写档的引入不得放宽它。 */
    @Test
    void 只读档工具面仍不含写工具() {
        ScoutService service = newScoutService();
        var names = service.readonlyFileTools().stream().map(t -> t.name()).toList();

        assertAll(
                () -> assertEquals(3, names.size(), "只读工具恰好三个：" + names),
                () -> assertTrue(names.stream().noneMatch(n -> n.contains("write") || n.contains("edit")),
                        "不得出现写工具：" + names));
    }

    /** 两档工具面必须不重叠到「只读档拿到写工具」——这是最危险的串味方向。 */
    @Test
    void 只读档白名单是可写档白名单的子集() {
        assertAll(
                () -> assertTrue(ScoutService.READONLY_FILE_TOOLS.stream()
                        .allMatch(ScoutService.WRITABLE_FILE_TOOLS::contains),
                        "只读白名单应全在可写白名单内"),
                () -> assertFalse(ScoutService.READONLY_FILE_TOOLS.contains("writeFile"),
                        "只读白名单不得含写工具"),
                () -> assertFalse(ScoutService.READONLY_FILE_TOOLS.contains("executeCommand"),
                        "只读白名单不得含命令工具"));
    }

    // ==================== 档位判定（在 TodoToolsTest 中断言——该判定是包内可见） ====================

    // ==================== 闸门参数（2026-12-25 拍板：3 路 / 500s） ====================

    /** 可写档并发上限默认 3。 */
    @Test
    void 可写档并发上限默认3() {
        assertEquals(3, ScoutService.DEFAULT_WRITABLE_MAX_CONCURRENT);
    }

    /** 可写档单路超时默认 500 秒。 */
    @Test
    void 可写档超时默认500秒() {
        assertEquals(500, ScoutService.DEFAULT_WRITABLE_TIMEOUT_SECONDS);
    }

    /** 记忆 id 前缀：可写档独立于 scout 与主会话。 */
    @Test
    void 可写档记忆id前缀独立() {
        assertAll(
                () -> assertTrue(ScoutService.WORKER_MEMORY_ID_PREFIX.startsWith("worker-")),
                () -> assertFalse(ScoutService.WORKER_MEMORY_ID_PREFIX.equals(ScoutService.MEMORY_ID_PREFIX),
                        "可写档与只读档记忆前缀不得相同"));
    }

    /** 可写档报告截断口径：超限首尾保留（错误信息常在尾部）。 */
    @Test
    void 可写档报告超限首尾保留() {
        String longText = "头".repeat(2000) + "中".repeat(5000) + "尾".repeat(2000);
        String out = ScoutService.truncateReport(longText);

        assertAll(
                () -> assertTrue(out.length() < longText.length(), "必须被截短"),
                () -> assertTrue(out.startsWith("头"), "头部保留"),
                () -> assertTrue(out.endsWith("尾"), "尾部保留"),
                () -> assertTrue(out.contains("已截断"), "带截断标记"));
    }

    /** 短报告原样返回。 */
    @Test
    void 可写档短报告原样返回() {
        assertEquals("短报告", ScoutService.truncateReport("短报告"));
    }

    /** 构造带 mock 依赖的 ScoutService（不碰真实模型）。 */
    private static ScoutService newScoutService() {
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<top.dddpeter.himate.web.WebFetchTools> provider =
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        return new ScoutService(
                org.mockito.Mockito.mock(top.dddpeter.himate.config.ModelFactory.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.service.ModelProfileCatalog.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.config.AgentTuningSettings.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.service.AssistantRegistry.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.tools.FileTools.class),
                provider);
    }

    /**
     * 构造真实 ShellTools（依赖全 mock）。
     *
     * <p>不能用 Mockito.mock(ShellTools.class)：mock 子类覆写方法、@Tool 注解不随之继承，
     * {@code ToolService.findTools} 反射扫不到 —— 扫出来的工具面是空的。
     */
    private static top.dddpeter.himate.tools.ShellTools newShellTools() {
        return new top.dddpeter.himate.tools.ShellTools(
                org.mockito.Mockito.mock(top.dddpeter.himate.tools.ShellProperties.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.tools.ShellGuard.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.tools.ShellConfirmService.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.tools.ShellSettings.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.tools.ShellHistoryStore.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.runtime.SubprocessEnv.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.chat.ChatModeService.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.service.StopSignalRegistry.class));
    }

    /** 构造真实 GitTools（依赖 mock）——理由同 {@link #newShellTools}。 */
    private static top.dddpeter.himate.tools.GitTools newGitTools() {
        return new top.dddpeter.himate.tools.GitTools(
                org.mockito.Mockito.mock(top.dddpeter.himate.tools.ShellSettings.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.runtime.SubprocessEnv.class));
    }
}
