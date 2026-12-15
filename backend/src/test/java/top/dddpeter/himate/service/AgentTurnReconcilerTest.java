package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.db.AgentTurnStore;
import top.dddpeter.himate.db.DbConfig;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 启动对账单测：正常对账生效、异常吞掉不阻断（启动路径绝不抛）。
 */
class AgentTurnReconcilerTest {

    @TempDir
    Path tempDir;

    private record Ctx(AgentTurnStore store, JdbcTemplate jdbc) {
    }

    private Ctx newCtx() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new Ctx(new AgentTurnStore(jdbc, new com.fasterxml.jackson.databind.ObjectMapper()), jdbc);
    }

    @Test
    void 对账标记遗留活跃回合() {
        Ctx ctx = newCtx();
        ctx.store().startTurn("s-rec", "遗留任务");
        // 把 updated_at 拨回 1 小时前，模拟上次进程的遗留行（必然早于对账器构造时刻）
        ctx.jdbc().update("UPDATE agent_turns SET updated_at = ? WHERE session_id = 's-rec'",
                System.currentTimeMillis() - 3600_000L);

        new AgentTurnReconciler(ctx.store()).reconcileOnStartup();

        assertTrue(ctx.store().latestInterrupted("s-rec", 24 * 3600_000L).isPresent(), "遗留回合应被标记 INTERRUPTED");
    }

    @Test
    void 构造时刻之后创建的回合不被误伤() throws Exception {
        Ctx ctx = newCtx();
        // 对账器先构造（=进程启动），之后创建的回合属于本进程，即便 ready 前接客也不误伤
        AgentTurnReconciler reconciler = new AgentTurnReconciler(ctx.store());
        // 确保回合时间戳严格晚于构造时刻（同毫秒边界在对账 SQL 的 <= 比较里会被圈进去）
        Thread.sleep(2);
        ctx.store().startTurn("s-fresh", "刚创建");
        reconciler.reconcileOnStartup();
        assertEquals(AgentTurnStore.RUNNING, ctx.store().findActiveBySession("s-fresh").status());
    }

    @Test
    void 构造时刻之前创建的遗留行即使快速重启也被对账() {
        Ctx ctx = newCtx();
        // 旧口径 30 秒宽限：快速重启（<30s）时遗留行会被误当新回合放走；新口径=构造时刻之前一律遗留
        ctx.store().startTurn("s-stale", "上次进程的任务");
        ctx.jdbc().update("UPDATE agent_turns SET updated_at = ? WHERE session_id = 's-stale'",
                System.currentTimeMillis() - 5_000L); // 只回拨 5 秒，比旧宽限窗口还新
        new AgentTurnReconciler(ctx.store()).reconcileOnStartup();
        assertTrue(ctx.store().latestInterrupted("s-stale", 60_000L).isPresent(),
                "构造时刻之前创建的行应被对账（旧 30s 口径漏掉的快速重启场景）");
    }

    @Test
    void 遗留AWAITING_APPROVAL回合对账后审批置EXPIRED() {
        Ctx ctx = newCtx();
        // 挂起等审批的回合崩在中途：回合中断 + PENDING 审批失效，一起收口
        String awaiting = ctx.store().startTurn("s-await", "等审批的任务");
        ctx.store().appendApproval(awaiting, "c1", "shell", "危险命令");
        ctx.store().markAwaitingApproval(awaiting);
        ctx.jdbc().update("UPDATE agent_turns SET updated_at = ? WHERE session_id = 's-await'",
                System.currentTimeMillis() - 3600_000L);

        new AgentTurnReconciler(ctx.store()).reconcileOnStartup();

        var turn = ctx.store().latestInterrupted("s-await", 24 * 3600_000L);
        assertTrue(turn.isPresent(), "AWAITING_APPROVAL 遗留回合被标 INTERRUPTED");
        assertEquals(1, turn.get().approvals().size(), "审批记录仍在");
        assertEquals(AgentTurnStore.APPROVAL_EXPIRED, turn.get().approvals().get(0).state(),
                "PENDING 审批随回合一并失效");
    }

    @Test
    void 终态回合不受对账波及() {
        Ctx ctx = newCtx();
        String done = ctx.store().startTurn("s-done", "已完成");
        ctx.store().finishTurn(done, AgentTurnStore.COMPLETED, null);
        String failed = ctx.store().startTurn("s-fail", "已失败");
        ctx.store().finishTurn(failed, AgentTurnStore.FAILED, "超时");
        ctx.jdbc().update("UPDATE agent_turns SET updated_at = ?",
                System.currentTimeMillis() - 3600_000L);

        new AgentTurnReconciler(ctx.store()).reconcileOnStartup();

        // 终态保持原样（interruptAllActive 只圈 RUNNING/AWAITING_APPROVAL），INTERRUPTED 计数为 0
        Integer interrupted = ctx.jdbc().queryForObject(
                "SELECT COUNT(*) FROM agent_turns WHERE status = 'INTERRUPTED'", Integer.class);
        assertEquals(0, interrupted, "终态回合不被对账改写");
        String doneStatus = ctx.jdbc().queryForObject(
                "SELECT status FROM agent_turns WHERE id = ?", String.class, done);
        assertEquals(AgentTurnStore.COMPLETED, doneStatus, "COMPLETED 保持原样");
        assertTrue(ctx.store().findResumable("s-fail", failed, 60_000L).isEmpty(),
                "FAILED 回合不可续跑（对账未把它复活）");
    }
}
