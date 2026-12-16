package top.dddpeter.himate.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 会话任务清单持久化单测：全量替换、跨会话隔离、重启（重开连接）后仍在。
 */
class TodoStoreTest {

    @TempDir
    Path tempDir;

    private TodoStore newStore() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new TodoStore(jdbc, new DataSourceTransactionManager(ds));
    }

    @Test
    void 全量替换往返与seq重排() {
        TodoStore store = newStore();
        store.replace("s1", List.of(
                new TodoStore.TodoItem("任务甲", "in_progress", "high"),
                new TodoStore.TodoItem("任务乙", "pending", null),
                new TodoStore.TodoItem("任务丙", "completed", "low")));

        List<TodoStore.TodoItem> items = store.find("s1");
        assertEquals(3, items.size());
        assertEquals("任务甲", items.get(0).content());
        assertEquals("high", items.get(0).priority());
        assertNull(items.get(1).priority());

        // 全量替换不含旧未完成任务 → 旧批封批保留（PLAN-TASK-RAIL），新清单 1 条
        store.replace("s1", List.of(new TodoStore.TodoItem("只剩一条", "pending", null)));
        List<TodoStore.TodoBatch> batches = store.findBatches("s1");
        assertEquals(2, batches.size());
        assertEquals(1, batches.get(0).items().size());
        assertEquals("只剩一条", batches.get(0).items().get(0).content());
        assertEquals(3, batches.get(1).items().size(), "旧批封批保留");
    }

    @Test
    void 空清单封批保留历史且会话隔离() {
        TodoStore store = newStore();
        store.replace("s1", List.of(new TodoStore.TodoItem("甲", "pending", null)));
        store.replace("s2", List.of(new TodoStore.TodoItem("乙", "pending", null)));
        // PLAN-TASK-RAIL：空清单=封批归档（历史随批保留），不再物理清空
        store.replace("s1", List.of());

        assertEquals(1, store.find("s1").size(), "空数组封批，历史保留");
        assertEquals(1, store.find("s2").size(), "s2 不受影响");
        assertTrue(store.find("未写过的会话").isEmpty());
    }

    @Test
    void 数据落盘跨连接可读() {
        // 模拟重启：重新建 Store（同一库文件），清单仍在
        newStore().replace("s1", List.of(new TodoStore.TodoItem("持久化任务", "pending", "medium")));
        List<TodoStore.TodoItem> items = newStore().find("s1");
        assertEquals(1, items.size());
        assertEquals("持久化任务", items.get(0).content());
        assertEquals("medium", items.get(0).priority());
    }

    @Test
    void 级联删除只清目标会话() {
        TodoStore store = newStore();
        store.replace("s1", List.of(
                new TodoStore.TodoItem("甲", "pending", null),
                new TodoStore.TodoItem("乙", "in_progress", "high")));
        store.replace("s2", List.of(new TodoStore.TodoItem("别会话的", "pending", null)));

        int removed = store.deleteBySession("s1");
        assertEquals(2, removed, "删掉 s1 的两条");
        assertTrue(store.find("s1").isEmpty());
        assertEquals(1, store.find("s2").size(), "s2 不受影响");
        assertEquals(0, store.deleteBySession("不存在的会话"), "再删返回 0");
    }

    @Test
    void 替换中途失败回滚不落半截清单() {
        TodoStore store = newStore();
        store.replace("s1", List.of(new TodoStore.TodoItem("旧任务", "pending", null)));

        // 第二条 content 为 null 触发 NOT NULL 约束失败——事务应整体回滚，旧清单原样保留
        List<TodoStore.TodoItem> poison = List.of(
                new TodoStore.TodoItem("新任务甲", "pending", null),
                new TodoStore.TodoItem(null, "pending", null));
        org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                () -> store.replace("s1", poison));

        List<TodoStore.TodoItem> items = store.find("s1");
        assertEquals(1, items.size(), "回滚后不留半截清单");
        assertEquals("旧任务", items.get(0).content(), "旧清单原样保留");
    }
}
