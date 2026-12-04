package top.dddpeter.himate.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SQLite 存储层单测：建库初始化、会话元数据、键值配置、消息副本（含旧 JSON 迁移）。
 */
class SessionMetaStoreTest {

    @TempDir
    Path tempDir;

    private org.springframework.transaction.PlatformTransactionManager txManager;

    private SessionMetaStore newMetaStore() throws Exception {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        txManager = new DataSourceTransactionManager(ds);
        return new SessionMetaStore(jdbc);
    }

    private top.dddpeter.himate.memory.SessionMessageStore newMessageStore() throws Exception {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        txManager = new DataSourceTransactionManager(ds);
        return new top.dddpeter.himate.memory.SessionMessageStore(
                tempDir.toString(), new com.fasterxml.jackson.databind.ObjectMapper(), jdbc, txManager);
    }

    @Test
    void 建库幂等且表存在() throws Exception {
        SessionMetaStore store = newMetaStore();
        store.upsertSession("s1", "测试会话", 1, 2);
        // 重复初始化不应报错
        DbConfig.initSchema(new JdbcTemplate(new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath())));
        assertEquals(1, store.listSessions().size());
    }

    @Test
    void 会话元数据增改删与排序() throws Exception {
        SessionMetaStore store = newMetaStore();
        store.upsertSession("a", "会话A", 100, 200);
        store.upsertSession("b", "会话B", 100, 300);
        // 同 id 更新取 MAX(updated_at)，不会被旧值回退
        store.upsertSession("a", "会话A改", 100, 150);

        List<Map<String, Object>> list = store.listSessions();
        assertEquals(2, list.size());
        assertEquals("b", list.get(0).get("id"));
        assertEquals("会话A改", list.get(1).get("title"));
        assertEquals(200L, ((Number) list.get(1).get("updated_at")).longValue());

        store.deleteSession("b");
        assertEquals(1, store.listSessions().size());
    }

    @Test
    void 配置键值读写与非法键拒绝() throws Exception {
        SessionMetaStore store = newMetaStore();
        assertNull(store.getConfig("activeSessionId"));
        store.putConfig("activeSessionId", "s-123");
        assertEquals("s-123", store.getConfig("activeSessionId"));
        store.putConfig("activeSessionId", "s-456");
        assertEquals("s-456", store.getConfig("activeSessionId"));
        assertThrows(IllegalArgumentException.class, () -> store.getConfig("../evil"));
        assertThrows(IllegalArgumentException.class, () -> store.putConfig("bad key!", "x"));
    }

    @Test
    void 消息副本存取与删除() throws Exception {
        var store = newMessageStore();
        List<Object> messages = List.of(
                Map.of("id", "m1", "role", "user", "content", "你好", "timestamp", 1),
                Map.of("id", "m2", "role", "assistant", "content", "你好呀", "timestamp", 2));
        store.save("s-9", messages);

        List<Object> loaded = store.load("s-9");
        assertEquals(2, loaded.size());
        assertEquals("m1", ((Map<?, ?>) loaded.get(0)).get("id"));

        // 覆盖保存（少一条）
        store.save("s-9", List.of(messages.get(1)));
        loaded = store.load("s-9");
        assertEquals(1, loaded.size());

        store.delete("s-9");
        assertTrue(store.load("s-9").isEmpty());
    }

    @Test
    void 旧JSON副本懒迁移入库() throws Exception {
        Path legacyDir = tempDir.resolve("sessions");
        Files.createDirectories(legacyDir);
        Files.writeString(legacyDir.resolve("legacy-s.json"),
                "[{\"id\":\"m1\",\"role\":\"user\",\"content\":\"历史\",\"timestamp\":5}]");

        var store = newMessageStore();
        List<Object> loaded = store.load("legacy-s");
        assertEquals(1, loaded.size());
        assertEquals("历史", ((Map<?, ?>) loaded.get(0)).get("content"));
        // 再读一次走库，结果一致
        assertEquals(1, store.load("legacy-s").size());
    }

    @Test
    void 非法sessionId拒绝() throws Exception {
        var store = newMessageStore();
        assertThrows(IllegalArgumentException.class, () -> store.save("../evil", List.of()));
        assertThrows(IllegalArgumentException.class, () -> store.load("../evil"));
        assertThrows(IllegalArgumentException.class, () -> store.load(""));
    }
}
