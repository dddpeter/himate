package top.dddpeter.himate.agent.scout;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ROADMAP 项 5「子代理未验项补验证」的单测层验证（PLAN-WRITABLE-SUBAGENT §8.3）。
 *
 * <p>对应三项未验项：
 * <ol>
 *   <li>ask/plan 档派发可写子代理必被拒（回执 status=rejected + 文案含「派发可写子代理」）；</li>
 *   <li>可写并发闸（默认 3）：同轮并发派 4 路，第 4 路 rejected，峰值在途数 ≤ 3；</li>
 *   <li>危险命令在子代理线程：FATAL 硬拒 / GUARDED 硬拒（拍板 B），均不留审批记录。</li>
 * </ol>
 *
 * <p>第 3 项的真实命令执行链由 {@code WorkerGuardTest} 覆盖；此处补 FATAL 侧探针，
 * 并钉住「子代理内不留确认项」的可观察行为。
 */
class ScoutWritableGateTest {

    // ==================== 1. ask/plan 档派发拒绝 ====================

    /** 只读档（ask/plan）派可写子代理：直接 rejected，文案含「派发可写子代理（改文件/跑命令）」。 */
    @Test
    void 只读档派发可写子代理被拒() {
        ScoutService service = newScoutService();
        var modeService = org.mockito.Mockito.mock(top.dddpeter.himate.chat.ChatModeService.class);
        org.mockito.Mockito.when(modeService.readOnly("s-ask")).thenReturn(true);
        org.mockito.Mockito.when(modeService.denial(org.mockito.Mockito.eq("s-ask"),
                org.mockito.Mockito.anyString()))
                .thenReturn("当前会话处于只读模式（ask），不能执行写操作。（被拦操作：派发可写子代理（改文件/跑命令））");
        injectModeService(service, modeService);

        var run = service.spawnWritable("改点文件", null, "s-ask");

        assertAll(
                () -> assertEquals("rejected", run.status(), "只读档派发必须拒绝"),
                () -> assertTrue(run.error() != null && run.error().contains("派发可写子代理"),
                        "回执文案须说明被拦操作: " + run.error()),
                () -> assertEquals(0, service.writableRunningCount(), "被拒不得占用并发位"));
    }

    // ==================== 2. 可写并发闸 ====================

    /** 同轮并发占位：在途数不得超过配置上限（CAS 占位，不多放进）。 */
    @Test
    void 并发占位不超上限() {
        ScoutService service = newScoutService();
        int limit = 3;
        var executor = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            var latch = new java.util.concurrent.CountDownLatch(1);
            var admitted = new java.util.concurrent.atomic.AtomicInteger();
            var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 4; i++) {
                futures.add(executor.submit(() -> {
                    latch.await();
                    return service.acquireWritableSlotForTest(limit) ? admitted.incrementAndGet() : 0;
                }));
            }
            latch.countDown();
            for (var f : futures) {
                f.get(5, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertAll(
                    () -> assertEquals(limit, admitted.get(), "放行数须恰为上限（不得多放进）"),
                    () -> assertEquals(limit, service.writableRunningCount(), "在途数须等于上限"));
        } catch (Exception e) {
            throw new AssertionError("并发占位验证异常", e);
        } finally {
            executor.shutdownNow();
        }
    }

    /** 上限内继续放行；达上限后再放行必拒。 */
    @Test
    void 达上限后占位被拒() {
        ScoutService service = newScoutService();
        assertTrue(service.acquireWritableSlotForTest(3));
        assertTrue(service.acquireWritableSlotForTest(3));
        assertTrue(service.acquireWritableSlotForTest(3));
        assertFalse(service.acquireWritableSlotForTest(3), "达上限后必须拒");
        assertEquals(3, service.writableRunningCount());
    }

    // ==================== 3. 子代理内危险命令硬拒 ====================

    /** FATAL 探针在子代理线程被硬拒：不执行、不留确认项。 */
    @Test
    void 子代理内fatal命令硬拒不留确认项() {
        var registry = new top.dddpeter.himate.service.StopSignalRegistry();
        top.dddpeter.himate.tools.StopCheck.bind(registry);
        try {
            top.dddpeter.himate.tools.ShellProperties props = new top.dddpeter.himate.tools.ShellProperties();
            props.setAllowed(true);
            props.setMode("auto");
            props.setFatalPatterns(java.util.List.of("(?i)himate-fatal-probe"));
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
                    tools.executeCommand("echo himate-fatal-probe", 3, null, "sess-fatal"));
            assertAll(
                    () -> assertFalse(out.contains("exitCode"), "fatal 不得真的执行: " + out),
                    () -> assertTrue(confirms.pending().isEmpty(), "fatal 不得登记确认项"));
        } finally {
            top.dddpeter.himate.tools.StopCheck.bind(null);
        }
    }

    // ==================== 辅助 ====================

    /** 注入字段依赖 chatModeService（字段注入，构造器不收）。 */
    private static void injectModeService(ScoutService service, top.dddpeter.himate.chat.ChatModeService mode) {
        try {
            var field = ScoutService.class.getDeclaredField("chatModeService");
            field.setAccessible(true);
            field.set(service, mode);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("注入 chatModeService 失败", e);
        }
    }

    /** 构造带 mock 依赖的 ScoutService。 */
    private static ScoutService newScoutService() {
        @SuppressWarnings("unchecked")
        org.springframework.beans.factory.ObjectProvider<top.dddpeter.himate.web.WebFetchTools> provider =
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        var tuning = org.mockito.Mockito.mock(top.dddpeter.himate.config.AgentTuningSettings.class);
        org.mockito.Mockito.when(tuning.workerMaxConcurrentOrDefault()).thenReturn(3);
        return new ScoutService(
                org.mockito.Mockito.mock(top.dddpeter.himate.config.ModelFactory.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.service.ModelProfileCatalog.class),
                tuning,
                org.mockito.Mockito.mock(top.dddpeter.himate.service.AssistantRegistry.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.tools.FileTools.class),
                provider);
    }
}
