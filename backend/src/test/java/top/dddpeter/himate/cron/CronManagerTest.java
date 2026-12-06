package top.dddpeter.himate.cron;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.db.CronJobStore;
import top.dddpeter.himate.db.DbConfig;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** CronManager 会话级联清理单测：删会话时任务行必须被清掉（评审 R1）。 */
class CronManagerTest {

    @TempDir
    Path tempDir;

    private CronJobStore newStore() throws Exception {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new CronJobStore(jdbc);
    }

    @Test
    void cancelBySession只清目标会话的任务() throws Exception {
        CronJobStore store = newStore();
        CronManager manager = new CronManager(store, Mockito.mock(CronDelivery.class));
        store.create("任务A", "* * * * *", "sess-a", "做点事", "TEXT", null);
        store.create("任务B", "* * * * *", "sess-b", "做点事", "TEXT", null);

        manager.cancelBySession("sess-a");

        assertEquals(0, store.listBySession("sess-a").size(), "目标会话任务应被级联删除");
        assertEquals(1, store.listAll().size(), "其他会话任务不受影响");
    }
}
