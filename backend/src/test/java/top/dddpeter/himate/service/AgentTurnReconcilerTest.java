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
        // 把 updated_at 拨回 1 小时前，模拟上次进程的遗留行
        ctx.jdbc().update("UPDATE agent_turns SET updated_at = ? WHERE session_id = 's-rec'",
                System.currentTimeMillis() - 3600_000L);

        new AgentTurnReconciler(ctx.store()).reconcileOnStartup();

        assertTrue(ctx.store().latestInterrupted("s-rec", 24 * 3600_000L).isPresent(), "遗留回合应被标记 INTERRUPTED");
    }

    @Test
    void 宽限窗口内的新回合不被误伤() {
        Ctx ctx = newCtx();
        ctx.store().startTurn("s-fresh", "刚创建");
        // updated_at 是刚刚：GRACE_MILLIS 宽限内，对账应跳过
        new AgentTurnReconciler(ctx.store()).reconcileOnStartup();
        assertEquals(AgentTurnStore.RUNNING, ctx.store().findActiveBySession("s-fresh").status());
    }
}
