package top.dddpeter.himate.a2a;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A2A 孤儿任务看门狗单测（PLAN-A2A-V1 #17）与出站脱敏（#8）。
 */
class A2aTaskWatchdogTest {

    @TempDir
    Path tempDir;

    private A2aTaskStore newStore() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        top.dddpeter.himate.db.DbConfig.initSchema(jdbc);
        return new A2aTaskStore(jdbc);
    }

    @Test
    void 超时未推进的任务被置失败() {
        A2aTaskStore store = newStore();
        store.create("t1", "s1", "user");
        var jdbc = new JdbcTemplate(new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath()));
        jdbc.update("UPDATE a2a_tasks SET updated_at = 1 WHERE id = 't1'");

        A2aTaskWatchdog watchdog = new A2aTaskWatchdog(store, 60);
        assertEquals(1, watchdog.sweep());
        assertEquals(JsonRpc.States.FAILED, store.find("t1").get("state"));
    }

    @Test
    void 终态任务不被扫() {
        A2aTaskStore store = newStore();
        store.create("t1", "s1", "user");
        store.update("t1", JsonRpc.States.COMPLETED, "done", null);
        var jdbc = new JdbcTemplate(new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath()));
        jdbc.update("UPDATE a2a_tasks SET updated_at = 1 WHERE id = 't1'");

        A2aTaskWatchdog watchdog = new A2aTaskWatchdog(store, 60);
        assertEquals(0, watchdog.sweep());
        assertEquals(JsonRpc.States.COMPLETED, store.find("t1").get("state"));
    }

    @Test
    void 出站脱敏遮蔽邮箱与凭证() {
        String out = A2aClient.redactOutbound("联系人 a@b.com，token sk-abcdef1234567890abc");
        assertFalse(out.contains("a@b.com"), "邮箱被遮蔽");
        assertFalse(out.contains("sk-abcdef1234567890abc"), "疑似 key 被遮蔽");
        assertTrue(out.contains("[redacted"));
    }

    @Test
    void 出站脱敏不伤普通文本() {
        String text = "帮我把这份季度报告的结论发给财务。";
        assertEquals(text, A2aClient.redactOutbound(text));
    }
}
