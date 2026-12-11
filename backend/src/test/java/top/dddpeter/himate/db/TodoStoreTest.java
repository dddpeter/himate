package top.dddpeter.himate.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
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
        return new TodoStore(jdbc);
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

        // 全量替换为 1 条：seq 重排 1..n，旧条目不留残骸
        store.replace("s1", List.of(new TodoStore.TodoItem("只剩一条", "pending", null)));
        items = store.find("s1");
        assertEquals(1, items.size());
        assertEquals("只剩一条", items.get(0).content());
    }

    @Test
    void 空清单清空且会话隔离() {
        TodoStore store = newStore();
        store.replace("s1", List.of(new TodoStore.TodoItem("甲", "pending", null)));
        store.replace("s2", List.of(new TodoStore.TodoItem("乙", "pending", null)));
        store.replace("s1", List.of());

        assertTrue(store.find("s1").isEmpty(), "空数组清空 s1");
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
}
