package top.dddpeter.himate.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.db.DbConfig;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 检查点归档的 SQLite 存取：会话内递增编号、原文原样还原、级联删除、非法 id 拒绝。
 */
class MemoryCheckpointStoreTest {

    @TempDir
    Path tempDir;

    private MemoryCheckpointStore newStore() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new MemoryCheckpointStore(jdbc, new DataSourceTransactionManager(ds), new ObjectMapper());
    }

    @Test
    void 检查点按会话递增且原文可原样还原() {
        MemoryCheckpointStore store = newStore();
        List<ChatMessage> first = List.of(SystemMessage.from("sys"), UserMessage.from("hi"), AiMessage.from("hello"));
        List<ChatMessage> second = List.of(UserMessage.from("第二段"));

        assertEquals(1, store.save("s1", MemoryCheckpointStore.KIND_COMPACT, first, 120, "摘要A"));
        assertEquals(2, store.save("s1", MemoryCheckpointStore.KIND_HARD_TRIM, second, 30, null));
        assertEquals(1, store.save("s2", MemoryCheckpointStore.KIND_COMPACT, second, 30, "摘要B"),
                "另一会话独立编号");

        List<MemoryCheckpointStore.Checkpoint> list = store.list("s1");
        assertEquals(2, list.size());
        MemoryCheckpointStore.Checkpoint cp = list.get(0);
        assertEquals(1, cp.seq());
        assertEquals(MemoryCheckpointStore.KIND_COMPACT, cp.kind());
        assertEquals(3, cp.messageCount());
        assertEquals(120, cp.estTokens());
        assertEquals("摘要A", cp.summary());
        assertTrue(cp.createdAt() > 0);
        assertEquals(MemoryCheckpointStore.KIND_HARD_TRIM, list.get(1).kind());
        assertNull(list.get(1).summary());

        // 反序列化后逐条相等、顺序不变
        assertEquals(first, store.messagesOf("s1", 1));
        assertEquals(second, store.messagesOf("s1", 2));
        assertEquals(3, store.messagesAsJson("s1", 1).size());
        // 不存在的检查点：空列表 / null，不抛异常
        assertTrue(store.messagesOf("s1", 9).isEmpty());
        assertNull(store.messagesAsJson("s1", 9));
    }

    @Test
    void 删除会话只清本会话的检查点() {
        MemoryCheckpointStore store = newStore();
        List<ChatMessage> msgs = List.of(UserMessage.from("a"));
        store.save("s1", MemoryCheckpointStore.KIND_COMPACT, msgs, 10, "x");
        store.save("s2", MemoryCheckpointStore.KIND_COMPACT, msgs, 10, "y");

        store.deleteSession("s1");

        assertTrue(store.list("s1").isEmpty());
        assertEquals(1, store.list("s2").size());
    }

    @Test
    void 非法会话id被拒绝() {
        MemoryCheckpointStore store = newStore();
        assertThrows(IllegalArgumentException.class, () -> store.list("../etc"));
        assertThrows(IllegalArgumentException.class, () -> store.deleteSession("'; DROP TABLE memory_checkpoints; --"));
        assertThrows(IllegalArgumentException.class,
                () -> store.save(null, MemoryCheckpointStore.KIND_COMPACT, List.of(), 0, null));
    }
}
