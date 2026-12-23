package top.dddpeter.himate.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.config.AgentTuningSettings;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.tools.StoragePathService;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 展示消息副本的输出循环清洗（2026-12-12 碎片复读事故）：save 入库前、load 读出时
 * 双侧清洗 assistant 文本里的循环墙（幂等），user 消息与未检出循环的消息原样保留。
 */
class SessionMessageStoreTest {

    /** 2026-12-12 事故形态的收尾碎片复读组。 */
    private static final String FRAG_ROUND =
            "Submitting. Done. Writing. OK. Submitting. Done. Let me write it. OK. Final. ";

    @TempDir
    Path tempDir;

    private record Db(SimpleDriverDataSource ds, JdbcTemplate jdbc) {}

    private Db newDb() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        jdbc.update("INSERT INTO sessions (id, title) VALUES (?, ?)", "s-1", "测试会话");
        return new Db(ds, jdbc);
    }

    private SessionMessageStore newStore(Db db) {
        StoragePathService paths = mock(StoragePathService.class);
        when(paths.root()).thenReturn(tempDir);
        return new SessionMessageStore(paths, new ObjectMapper(), db.jdbc(),
                new DataSourceTransactionManager(db.ds()));
    }

    private static String dirtyContent() {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            body.append("第 ").append(i).append(" 步分析，检查节点连接与采样参数配置是否正确，确认输出格式。");
        }
        return body.append(FRAG_ROUND.repeat(30)).toString();
    }

    private static Map<String, Object> message(String id, String role, String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("role", role);
        m.put("type", "text");
        m.put("content", content);
        m.put("isStreaming", false);
        m.put("stopped", true);
        return m;
    }

    @Test
    void save循环墙消息原样落库() throws Exception {
        // 2026-12-12 砍除内容检测后的口径：展示副本不再改写文本，循环处置收敛到结构层
        Db db = newDb();
        ObjectMapper om = new ObjectMapper();
        Map<String, Object> user = message("m1", "user", "帮我看看这张图");
        String dirty = dirtyContent();
        Map<String, Object> ai = message("m2", "assistant", dirty);
        newStore(db).save("s-1", List.of(user, ai));

        String payload = db.jdbc().queryForObject(
                "SELECT payload FROM messages WHERE session_id = ? AND id = ?", String.class, "s-1", "m2");
        Map<?, ?> saved = om.readValue(payload, Map.class);
        assertEquals(dirty, saved.get("content"), "副本原样落库，不改写文本");
        assertEquals(false, saved.get("isStreaming"), "其余字段原样保留");
        assertEquals(true, saved.get("stopped"));

        // user 消息原样
        String userPayload = db.jdbc().queryForObject(
                "SELECT payload FROM messages WHERE session_id = ? AND id = ?", String.class, "s-1", "m1");
        assertTrue(userPayload.contains("帮我看看"));
    }

    @Test
    void load存量消息原样返回() throws Exception {
        Db db = newDb();
        ObjectMapper om = new ObjectMapper();
        String dirty = dirtyContent();
        db.jdbc().update("INSERT INTO messages (session_id, id, payload, timestamp) VALUES (?, ?, ?, ?)",
                "s-1", "m1", om.writeValueAsString(message("m1", "assistant", dirty)), 1L);

        List<Object> loaded = newStore(db).load("s-1");
        assertEquals(1, loaded.size());
        Map<?, ?> msg = (Map<?, ?>) loaded.get(0);
        assertEquals(dirty, msg.get("content"), "读出原样返回，不改写文本");
    }

    @Test
    void 无循环消息原样保留() throws Exception {
        Db db = newDb();
        ObjectMapper om = new ObjectMapper();
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            body.append("第 ").append(i).append(" 步分析，检查节点连接与采样参数配置是否正确，确认输出格式。");
        }
        Map<String, Object> ai = message("m1", "assistant", body.toString());
        newStore(db).save("s-1", List.of(ai));

        String payload = db.jdbc().queryForObject(
                "SELECT payload FROM messages WHERE session_id = ? AND id = ?", String.class, "s-1", "m1");
        assertEquals(body.toString(), om.readValue(payload, Map.class).get("content"), "无循环的合法回复原样落库");
    }

    @Test
    void 清洗幂等二次保存不再变化() throws Exception {
        Db db = newDb();
        ObjectMapper om = new ObjectMapper();
        Map<String, Object> ai = message("m1", "assistant", dirtyContent());
        SessionMessageStore store = newStore(db);
        store.save("s-1", List.of(ai));
        String first = db.jdbc().queryForObject(
                "SELECT payload FROM messages WHERE session_id = ? AND id = ?", String.class, "s-1", "m1");

        // 前端把清洗后的副本原样 PUT 回来：二次清洗不变化
        List<Object> reloaded = store.load("s-1");
        store.save("s-1", reloaded);
        String second = db.jdbc().queryForObject(
                "SELECT payload FROM messages WHERE session_id = ? AND id = ?", String.class, "s-1", "m1");
        Map<?, ?> saved = om.readValue(second, Map.class);
        assertFalse((Boolean) saved.get("stopped") == null, "payload 结构完整");
        assertEquals(om.readValue(first, Map.class).get("content"), saved.get("content"), "清洗幂等");
    }

    @Test
    void 超大工具输出落库前截断_小输出原样保留() throws Exception {
        Db db = newDb();
        ObjectMapper om = new ObjectMapper();
        String big = "x".repeat(SessionMessageStore.MAX_PAYLOAD_CHARS + 10_000);
        Map<String, Object> ai = message("m1", "assistant", "正文");
        ai.put("toolCalls", List.of(
                Map.of("id", "t1", "name", "web_fetch", "output", big),
                Map.of("id", "t2", "name", "grep", "output", "短输出")));
        newStore(db).save("s-1", List.of(ai));

        Map<?, ?> saved = om.readValue(db.jdbc().queryForObject(
                "SELECT payload FROM messages WHERE session_id = ? AND id = ?", String.class, "s-1", "m1"), Map.class);
        List<?> toolCalls = (List<?>) saved.get("toolCalls");
        String capped = (String) ((Map<?, ?>) toolCalls.get(0)).get("output");
        assertTrue(capped.length() < big.length() / 2, "超大输出被截断");
        assertTrue(capped.startsWith("x".repeat(100)) && capped.endsWith("x".repeat(100)), "首尾各保留一段");
        assertTrue(capped.contains("已截断，原始 " + big.length() + " 字符"), "带原始长度标记");
        assertEquals("短输出", ((Map<?, ?>) toolCalls.get(1)).get("output"), "小输出不受影响");
        assertEquals("正文", saved.get("content"), "正文不受影响");
    }

    @Test
    void 工具输出总量未超限_整条消息原样落库() throws Exception {
        Db db = newDb();
        ObjectMapper om = new ObjectMapper();
        Map<String, Object> ai = message("m1", "assistant", "正文");
        ai.put("toolCalls", List.of(Map.of("id", "t1", "name", "grep", "output", "y".repeat(50_000))));
        newStore(db).save("s-1", List.of(ai));

        Map<?, ?> saved = om.readValue(db.jdbc().queryForObject(
                "SELECT payload FROM messages WHERE session_id = ? AND id = ?", String.class, "s-1", "m1"), Map.class);
        assertEquals(50_000, ((String) ((Map<?, ?>) ((List<?>) saved.get("toolCalls")).get(0)).get("output")).length(),
                "总量未超 400K 阈值不截断");
    }
}
