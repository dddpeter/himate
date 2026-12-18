package top.dddpeter.himate.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.config.AgentTuningSettings;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
                new top.dddpeter.himate.tools.StoragePathService(
                        org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class),
                        tempDir.resolve("storage").toString()),
                new com.fasterxml.jackson.databind.ObjectMapper(), jdbc, txManager);    }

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
    void 标题按来源单向升级_auto不覆盖semantic() throws Exception {
        SessionMetaStore store = newMetaStore();
        store.upsertSession("s", "语义标题", 100, 100, SessionMetaStore.TITLE_SOURCE_SEMANTIC);
        // 旧窗口的 auto 推送（时间更新）不能盖掉语义标题
        store.upsertSession("s", "首条消息摘录", 100, 200, SessionMetaStore.TITLE_SOURCE_AUTO);

        Map<String, Object> row = store.listSessions().get(0);
        assertEquals("语义标题", row.get("title"));
        assertEquals("semantic", row.get("title_source"));
        assertEquals(200L, ((Number) row.get("updated_at")).longValue(), "updated_at 仍取较大值");
    }

    @Test
    void 语义标题可覆盖auto_用户重命名最高() throws Exception {
        SessionMetaStore store = newMetaStore();
        store.upsertSession("s", "首条消息", 100, 100, "auto");
        store.upsertSession("s", "语义标题", 100, 110, "semantic");
        assertEquals("语义标题", store.listSessions().get(0).get("title"), "semantic 可升级 auto");

        // 用户重命名后，semantic / auto 都不能覆盖
        store.upsertSession("s", "我的名字", 100, 120, "user");
        store.upsertSession("s", "语义标题2", 100, 130, "semantic");
        store.upsertSession("s", "自动标题", 100, 140, "auto");
        Map<String, Object> row = store.listSessions().get(0);
        assertEquals("我的名字", row.get("title"));
        assertEquals("user", row.get("title_source"));
    }

    @Test
    void LLM回写不覆盖用户重命名() throws Exception {
        SessionMetaStore store = newMetaStore();
        store.upsertSession("s", "我的名字", 100, 100, "user");
        assertFalse(store.updateTitle("s", "LLM 标题"), "用户改名后 LLM 回写应被拒");
        assertEquals("我的名字", store.listSessions().get(0).get("title"));
    }

    @Test
    void 未知来源按auto处理() {
        assertEquals("auto", SessionMetaStore.normalizeSource(null));
        assertEquals("auto", SessionMetaStore.normalizeSource("bogus"));
        assertEquals("semantic", SessionMetaStore.normalizeSource("semantic"));
        assertEquals("user", SessionMetaStore.normalizeSource("user"));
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
        // 副本只落在真实存在的会话下（save 会拒绝不存在的会话，防已删会话消息复活）
        try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
             var stmt = conn.createStatement()) {
            stmt.execute("INSERT INTO sessions (id, title, created_at, updated_at) VALUES ('s-9', 't', 1, 1)");
        }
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
        Path legacyDir = tempDir.resolve("storage/sessions");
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
    void 置顶开关与归档联动() throws Exception {
        SessionMetaStore store = newMetaStore();
        store.upsertSession("p1", "置顶会话", 1, 2);
        store.upsertSession("p2", "另一会话", 1, 3);

        assertTrue(store.setPinned("p1", true));
        assertEquals(1, ((Number) store.listSessions().stream()
                .filter(r -> "p1".equals(r.get("id"))).findFirst().orElseThrow().get("pinned")).intValue());
        assertEquals(0, ((Number) store.listSessions().stream()
                .filter(r -> "p2".equals(r.get("id"))).findFirst().orElseThrow().get("pinned")).intValue());

        // 取消置顶
        assertTrue(store.setPinned("p1", false));
        assertEquals(0, ((Number) store.listSessions().stream()
                .filter(r -> "p1".equals(r.get("id"))).findFirst().orElseThrow().get("pinned")).intValue());

        // 归档清掉置顶标志：置顶区只收未归档会话，不出现「已归档又置顶」
        store.setPinned("p1", true);
        store.setArchived("p1", true);
        assertEquals(0, ((Number) store.listSessions().stream()
                .filter(r -> "p1".equals(r.get("id"))).findFirst().orElseThrow().get("pinned")).intValue());

        // 已归档会话不可置顶（置顶无效，返回 false）
        assertFalse(store.setPinned("p1", true));
        // 不存在的会话同样返回 false
        assertFalse(store.setPinned("nope", true));
        // 取消置顶对不存在的会话也返回 false
        assertFalse(store.setPinned("nope", false));
    }

    @Test
    void 非法sessionId拒绝() throws Exception {
        var store = newMessageStore();
        assertThrows(IllegalArgumentException.class, () -> store.save("../evil", List.of()));
        assertThrows(IllegalArgumentException.class, () -> store.load("../evil"));
        assertThrows(IllegalArgumentException.class, () -> store.load(""));
    }

    @Test
    void 会话来源按绑定与任务派生_飞书优先于A2A() throws Exception {
        SessionMetaStore store = newMetaStore();
        store.upsertSession("web-s", "网页会话", 1, 1);
        store.upsertSession("fs-s", "飞书会话", 1, 2);
        store.upsertSession("a2a-s", "A2A会话", 1, 3);
        store.upsertSession("both-s", "双来源会话", 1, 4);
        var jdbc = new JdbcTemplate(new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath()));
        // channel_bindings 由 ChannelBindingRegistry 自建，纯 Store 单测里手工补齐
        jdbc.execute("CREATE TABLE IF NOT EXISTS channel_bindings (channel_type TEXT NOT NULL, chat_id TEXT NOT NULL, "
                + "chat_type TEXT, session_id TEXT NOT NULL, created_at INTEGER NOT NULL)");
        jdbc.update("INSERT INTO channel_bindings (channel_type, chat_id, chat_type, session_id, created_at) "
                + "VALUES ('feishu', 'c1', 'p2p', 'fs-s', 1)");
        jdbc.update("INSERT INTO a2a_tasks (id, session_id, state, created_at, updated_at) "
                + "VALUES ('t1', 'a2a-s', 'completed', 1, 1)");
        jdbc.update("INSERT INTO channel_bindings (channel_type, chat_id, chat_type, session_id, created_at) "
                + "VALUES ('feishu', 'c2', 'group', 'both-s', 1)");
        jdbc.update("INSERT INTO a2a_tasks (id, session_id, state, created_at, updated_at) "
                + "VALUES ('t2', 'both-s', 'working', 1, 1)");

        Map<String, String> source = store.listSessions().stream()
                .collect(java.util.stream.Collectors.toMap(r -> String.valueOf(r.get("id")),
                        r -> String.valueOf(r.get("source"))));
        assertEquals("web", source.get("web-s"));
        assertEquals("feishu", source.get("fs-s"));
        assertEquals("a2a", source.get("a2a-s"));
        assertEquals("feishu", source.get("both-s"), "同时命中时渠道绑定优先");
    }
}
