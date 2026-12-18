package top.dddpeter.himate.a2a;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A2A 任务表持久化单测（PLAN-A2A）：建表幂等、状态流转、级联删除、跨连接可读。
 */
class A2aTaskStoreTest {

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
    void 建表与初始状态() {
        A2aTaskStore store = newStore();
        store.create("t1", "s1");
        Map<String, Object> row = store.find("t1");
        assertNotNull(row);
        assertEquals("t1", row.get("id"));
        assertEquals("s1", row.get("session_id"));
        assertEquals(JsonRpc.States.SUBMITTED, row.get("state"));
        assertNull(store.find("不存在的任务"));
    }

    @Test
    void 状态流转与正文落库() {
        A2aTaskStore store = newStore();
        store.create("t1", "s1");
        store.update("t1", JsonRpc.States.WORKING, "半截正文", null);
        Map<String, Object> row = store.find("t1");
        assertEquals(JsonRpc.States.WORKING, row.get("state"));
        assertEquals("半截正文", row.get("last_text"));

        store.update("t1", JsonRpc.States.COMPLETED, "完整正文", null);
        assertEquals(JsonRpc.States.COMPLETED, store.find("t1").get("state"));
        assertEquals("完整正文", store.find("t1").get("last_text"));
    }

    @Test
    void 确认卡态inputRequired可落库() {
        A2aTaskStore store = newStore();
        store.create("t1", "s1");
        store.update("t1", JsonRpc.States.INPUT_REQUIRED, null, null);
        assertEquals(JsonRpc.States.INPUT_REQUIRED, store.find("t1").get("state"));
    }

    @Test
    void 按会话查询与级联删除() {
        A2aTaskStore store = newStore();
        store.create("t1", "s1");
        store.create("t2", "s1");
        store.create("t3", "s2");

        List<Map<String, Object>> byS1 = store.findBySession("s1");
        assertEquals(2, byS1.size());
        assertEquals(3, store.countAll());

        assertEquals(2, store.deleteBySession("s1"));
        assertTrue(store.findBySession("s1").isEmpty());
        assertEquals(1, store.findBySession("s2").size(), "别会话不受影响");
        assertEquals(0, store.deleteBySession("不存在的会话"));
    }

    @Test
    void 数据落盘跨连接可读() {
        newStore().create("t1", "s1");
        A2aTaskStore reopened = newStore();
        assertNotNull(reopened.find("t1"), "重开连接后任务仍在");
        assertEquals("s1", reopened.find("t1").get("session_id"));
    }
}
