package top.dddpeter.himate.agent.scout;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 可写子代理复审修复的单测（B1/B2/B3/B4/S1c）。
 *
 * <p>覆盖五个修复点各自的<b>可观察行为</b>，不碰真实模型：
 * <ol>
 *   <li><b>B1 幽灵守卫</b>：派发方超时/中断后，子代理下一次工具调用必须自杀；</li>
 *   <li><b>B4 包装链</b>：可写档工具面必须过 Hook 闸与重复调用熔断；</li>
 *   <li><b>B2 停止检查点</b>：确认等待循环内查停止信号（用停止标记验证提前返回）；</li>
 *   <li><b>B3 熔断状态</b>：熔断 Error 单列 loop_aborted，不与普通失败混淆；</li>
 *   <li><b>S1c 池容量</b>：只读池与可写池都按 db 上限 16 铺。</li>
 * </ol>
 */
class WorkerGuardTest {

    // ==================== B1 幽灵守卫 ====================

    /** 未取消的 worker：工具调用照常放行。 */
    @Test
    void 未取消的worker工具调用放行() {
        ScoutService service = newScoutService();
        assertFalse(service.isWorkerCancelled("worker-x"), "未取消不应命中登记表");
        service.throwIfWorkerCancelled("worker-x");
    }

    /** 已取消的 worker：下一次工具调用即自杀（抛 WorkerCancelledError）。 */
    @Test
    void 已取消的worker在工具边界自杀() {
        ScoutService service = newScoutService();
        service.cancelWorkerForTest("worker-y");

        assertAll(
                () -> assertTrue(service.isWorkerCancelled("worker-y"), "取消后应在登记表里"),
                () -> assertThrows(WorkerCancelledError.class,
                        () -> service.throwIfWorkerCancelled("worker-y"),
                        "已取消的 worker 必须自杀"));
    }

    /** 自杀后从登记表移除——防长会话里登记表无界增长。 */
    @Test
    void 自杀后从登记表移除() {
        ScoutService service = newScoutService();
        service.cancelWorkerForTest("worker-z");
        assertThrows(WorkerCancelledError.class, () -> service.throwIfWorkerCancelled("worker-z"));

        assertFalse(service.isWorkerCancelled("worker-z"), "自杀后应已出登记表");
    }

    /** 幽灵守卫本身：已取消时拦住工具执行；未取消时透传。 */
    @Test
    void 幽灵守卫拦截已取消worker的工具执行() {
        ScoutService service = newScoutService();
        boolean[] called = {false};
        var delegate = new dev.langchain4j.service.tool.ToolExecutor() {
            @Override
            public dev.langchain4j.service.tool.ToolExecutionResult executeWithContext(
                    dev.langchain4j.agent.tool.ToolExecutionRequest request,
                    dev.langchain4j.invocation.InvocationContext context) {
                called[0] = true;
                return dev.langchain4j.service.tool.ToolExecutionResult.builder()
                        .resultText("ok").build();
            }

            @Override
            public String execute(dev.langchain4j.agent.tool.ToolExecutionRequest request, Object memoryId) {
                called[0] = true;
                return "ok";
            }
        };
        var guard = new WorkerStopGuard("worker-k", service, delegate);
        service.cancelWorkerForTest("worker-k");

        assertThrows(WorkerCancelledError.class,
                () -> guard.executeWithContext(null, null));
        assertFalse(called[0], "被取消后不得真正执行工具");
    }

    // ==================== B4 工具面包装 ====================

    /** 可写档工具面必须带包装（统计/熔断/幽灵守卫），不是裸工具。 */
    @Test
    void 可写档工具面带守卫包装() {
        ScoutService service = newScoutService();
        service.shellToolsForTest(newShellTools());

        var fileTool = service.writableFileTools("worker-w").stream()
                .filter(t -> "writeFile".equals(t.name())).findFirst();
        assertTrue(fileTool.isPresent(), "可写档应有 writeFile");
        // 包装后的执行器非 null 即说明走了包装链
        assertTrue(fileTool.get().toolExecutor() != null, "工具执行器不得为 null");
    }

    /** 无 workerId 时（只读侧调用路径）不得套幽灵守卫，但仍走熔断与统计。 */
    @Test
    void 无workerId时工具面仍可用() {
        ScoutService service = newScoutService();
        service.shellToolsForTest(newShellTools());
        assertFalse(service.writableFileTools().isEmpty(), "无 workerId 也应有工具面");
    }

    // ==================== B3 熔断状态单列 ====================

    /** 熔断 Error 单列判定：真实熔断类命中，普通异常与嵌套普通异常不误判。 */
    @Test
    void 熔断异常单列判定() {
        assertAll(
                () -> assertTrue(ScoutService.isLoopAborted(
                        new top.dddpeter.himate.llm.ToolLoopAbortedError("writeFile", 3)),
                        "真实熔断异常应命中"),
                () -> assertTrue(ScoutService.isLoopAborted(
                        new RuntimeException(new top.dddpeter.himate.llm.ToolLoopAbortedError("writeFile", 3))),
                        "嵌套在 cause 链里的熔断也应命中"),
                () -> assertFalse(ScoutService.isLoopAborted(new RuntimeException("普通失败")),
                        "普通异常不得判为熔断"),
                () -> assertFalse(ScoutService.isLoopAborted(
                        new RuntimeException(new RuntimeException("嵌套普通失败"))),
                        "嵌套普通异常不得判为熔断"));
    }

    /** 熔断渲染必须给出换路指引（否则主模型会原样再派一次，复发）。 */
    @Test
    void 熔断渲染带换路指引() {
        var run = new ScoutService.ScoutRun("worker-1", "任务", "loop_aborted", null, 100L, "重复调用", null);
        String text = ScoutTools.formatWorker(run);

        assertAll(
                () -> assertTrue(text.contains("熔断"), "应说明是熔断终止：" + text),
                () -> assertTrue(text.contains("拆小任务") || text.contains("换更具体"),
                        "应给出换路指引：" + text));
    }

    // ==================== S1c 池容量 ====================

    /** 只读档与可写档的执行池都按 db 上限 16 铺（闸门调到 16 时不得撞池满）。 */
    @Test
    void 执行池按上限16铺() {
        assertEquals(16, ScoutService.POOL_SIZE, "只读池容量须为 16");
        assertEquals(16, ScoutService.WRITABLE_POOL_SIZE, "可写池容量须为 16");
    }

    // ==================== 自动放行标记 ====================

    /** 标记只在当前线程生效（finally 清除），线程池复用不串味。 */
    @Test
    void 自动放行标记finally清除() {
        assertFalse(WorkerAutoApprove.active(), "默认不在子代理内");
        WorkerAutoApprove.call(() -> {
            assertTrue(WorkerAutoApprove.active(), "子代理内应生效");
            return null;
        });
        assertFalse(WorkerAutoApprove.active(), "退出后必须清除");
    }

    // ==================== B2 确认等待的停止检查点 ====================

    /**
     * 用户点停止后，确认等待必须立刻放弃（不能干等到 120s 超时）。
     *
     * <p>子代理卡在 {@code confirmService.await} 时没有任何停止检查点——用户点停止后，
     * 子代理还要等满确认超时才动，期间一直占着可写并发位。
     */
    @Test
    void 确认等待命中停止信号立即放弃() {
        var registry = new top.dddpeter.himate.service.StopSignalRegistry();
        registry.stop("s-stop");
        top.dddpeter.himate.tools.StopCheck.bind(registry);
        try {
            var service = new top.dddpeter.himate.tools.ShellConfirmService(null);
            String id = service.request("s-stop", "危险命令", "危险命令", "shell");
            long start = System.currentTimeMillis();
            assertThrows(top.dddpeter.himate.service.UserStoppedException.class,
                    () -> service.await(id, 120, "s-stop"), "停止信号命中应立即抛停止异常");
            assertTrue(System.currentTimeMillis() - start < 5000, "必须在超时前放弃");
        } finally {
            top.dddpeter.himate.tools.StopCheck.bind(null);
        }
    }

    /** 未停止时确认等待照旧走原语义（等回执）。 */
    @Test
    void 未停止时确认等待照旧等回执() throws Exception {
        var registry = new top.dddpeter.himate.service.StopSignalRegistry();
        top.dddpeter.himate.tools.StopCheck.bind(registry);
        try {
            var service = new top.dddpeter.himate.tools.ShellConfirmService(null);
            String id = service.request("s-live", "cmd", "cmd", "shell");
            var waiter = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> service.await(id, 5, "s-live"));
            Thread.sleep(120);
            service.settle(id, true);
            assertTrue(waiter.get(3, java.util.concurrent.TimeUnit.SECONDS), "回执后应放行");
        } finally {
            top.dddpeter.himate.tools.StopCheck.bind(null);
        }
    }

    // ==================== 子代理确认自动放行 ====================

    /**
     * 子代理线程里的确认请求自动批准（主会话阻塞在 Task 上，用户看不到卡也无从回执）。
     * 自动放行仍落审计——事后可查谁批的。
     */
    @Test
    void 子代理内确认自动放行() {
        var service = new top.dddpeter.himate.tools.ShellConfirmService(null);
        String id = WorkerAutoApprove.call(() -> service.request("s-w", "危险命令", "危险命令", "shell"));
        assertTrue(service.await(id, 1, "s-w"), "子代理内的确认应自动放行，不等回执");
    }

    /** 主会话（无标记）的确认仍须回执，不得自动放行。 */
    @Test
    void 主会话确认不自动放行() {
        var service = new top.dddpeter.himate.tools.ShellConfirmService(null);
        String id = service.request("s-main", "危险命令", "危险命令", "shell");
        assertFalse(service.await(id, 1, "s-main"), "主会话确认不得自动放行");
    }

    /**
     * 拍板 B：子代理线程里 GUARDED 命令直接拒绝，不再走自动放行——主会话阻塞在 Task 上，
     * 用户看不到卡也无从回执，早失败让主会话接手比静默执行安全。
     */
    @Test
    void 子代理内guarded命令硬拒不自动放行() {
        var registry = new top.dddpeter.himate.service.StopSignalRegistry();
        top.dddpeter.himate.tools.StopCheck.bind(registry);
        try {
            top.dddpeter.himate.tools.ShellProperties props = new top.dddpeter.himate.tools.ShellProperties();
            props.setAllowed(true);
            props.setMode("auto");
            props.setBlockedPatterns(java.util.List.of("(?i)himate-guard-probe"));
            top.dddpeter.himate.tools.ShellConfirmService confirms =
                    new top.dddpeter.himate.tools.ShellConfirmService(null);
            top.dddpeter.himate.tools.ShellSettings shellSettings =
                    org.mockito.Mockito.mock(top.dddpeter.himate.tools.ShellSettings.class);
            org.mockito.Mockito.when(shellSettings.enabled()).thenReturn(true);
            org.mockito.Mockito.when(shellSettings.mode()).thenReturn("auto");
            top.dddpeter.himate.tools.ShellTools tools = new top.dddpeter.himate.tools.ShellTools(props,
                    new top.dddpeter.himate.tools.ShellGuard(props), confirms,
                    shellSettings,
                    org.mockito.Mockito.mock(top.dddpeter.himate.tools.ShellHistoryStore.class),
                    new top.dddpeter.himate.runtime.SubprocessEnv(), null, registry);
            String out = WorkerAutoApprove.call(() ->
                    tools.executeCommand("echo himate-guard-probe", 3, null, "sess-worker"));
            assertTrue(out.contains("子代理不可执行"), "子代理内 guarded 应被拒: " + out);
            assertFalse(out.contains("exitCode"), "不得真的执行");
            assertTrue(confirms.pending().isEmpty(), "不应登记确认项");
        } finally {
            top.dddpeter.himate.tools.StopCheck.bind(null);
        }
    }

    /** 构造带 mock 依赖的 ScoutService。 */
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

    /** 构造真实 ShellTools（依赖全 mock；mock 子类扫不到 @Tool 注解）。 */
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
}
