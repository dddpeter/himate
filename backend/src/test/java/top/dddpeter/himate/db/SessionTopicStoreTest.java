package top.dddpeter.himate.db;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 会话主题轨迹存取（PLAN-TOPIC-TIMELINE）：
 * 同主题只延长区间、换题才起新行；seq 会话内递增；历史无数据返回空不补录。
 */
class SessionTopicStoreTest {

    @TempDir
    Path tmp;

    private SessionTopicStore store;

    @BeforeEach
    void setUp() throws Exception {
        store = newStore(tmp.resolve("himate.db"));
    }

    private static SessionTopicStore newStore(Path file) throws Exception {
        var ds = new SimpleDriverDataSource();
        ds.setDriverClass(Class.forName("org.sqlite.JDBC").asSubclass(java.sql.Driver.class));
        ds.setUrl("jdbc:sqlite:" + file.toAbsolutePath());
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new SessionTopicStore(jdbc);
    }

    @Test
    void 首轮起新段() {
        assertTrue(store.appendOrExtend("s1", "主题排查", 1, 1000L), "首轮必须起新段");
        List<Map<String, Object>> rows = store.list("s1");
        assertEquals(1, rows.size());
        assertEquals(1, ((Number) rows.get(0).get("seq")).intValue(), "seq 从 1 起");
        assertEquals("主题排查", rows.get(0).get("label"));
        assertEquals(1, ((Number) rows.get(0).get("startTurn")).intValue());
        assertEquals(1, ((Number) rows.get(0).get("endTurn")).intValue());
    }

    @Test
    void 同主题只延长区间不起新行() {
        store.appendOrExtend("s1", "主题排查", 1, 1000L);
        assertFalse(store.appendOrExtend("s1", "主题排查", 2, 2000L), "同主题应延续，返回 false");
        assertFalse(store.appendOrExtend("s1", "主题排查", 3, 3000L));
        List<Map<String, Object>> rows = store.list("s1");
        assertEquals(1, rows.size(), "同主题三轮仍只有一段，不能逐轮堆节点");
        assertEquals(1, ((Number) rows.get(0).get("startTurn")).intValue(), "起点不动");
        assertEquals(3, ((Number) rows.get(0).get("endTurn")).intValue(), "终点延长到本轮");
        assertEquals(3000L, ((Number) rows.get(0).get("endAt")).longValue());
    }

    @Test
    void 换题起新段且seq递增() {
        store.appendOrExtend("s1", "主题A", 1, 1000L);
        store.appendOrExtend("s1", "主题A", 2, 2000L);
        assertTrue(store.appendOrExtend("s1", "主题B", 3, 3000L), "换题必须起新段");
        List<Map<String, Object>> rows = store.list("s1");
        assertEquals(2, rows.size());
        assertEquals(1, ((Number) rows.get(0).get("seq")).intValue());
        assertEquals(2, ((Number) rows.get(1).get("seq")).intValue(), "seq 会话内递增");
        assertEquals("主题B", rows.get(1).get("label"));
        // 前一段的区间不被后一段改写
        assertEquals(2, ((Number) rows.get(0).get("endTurn")).intValue());
    }

    @Test
    void 多会话互不串扰() {
        store.appendOrExtend("s1", "主题A", 1, 1000L);
        store.appendOrExtend("s2", "主题X", 1, 1000L);
        assertEquals("主题A", store.currentLabel("s1"));
        assertEquals("主题X", store.currentLabel("s2"));
        assertTrue(store.appendOrExtend("s2", "主题Y", 2, 2000L), "s2 换题独立判定");
        assertEquals("主题A", store.currentLabel("s1"), "s1 不受 s2 换题影响");
        assertEquals(1, store.list("s1").size());
        assertEquals(2, store.list("s2").size());
    }

    @Test
    void 无轨迹会话返回空列表与空主题名() {
        assertTrue(store.list("never-used").isEmpty(), "历史会话无数据必须返回空，不回填");
        assertNull(store.currentLabel("never-used"));
    }

    @Test
    void 空会话id与空主题名不落库() {
        assertFalse(store.appendOrExtend(null, "主题", 1, 1000L));
        assertFalse(store.appendOrExtend("  ", "主题", 1, 1000L));
        assertFalse(store.appendOrExtend("s1", "", 1, 1000L), "空主题名不落库");
        assertFalse(store.appendOrExtend("s1", "   ", 1, 1000L));
        assertTrue(store.list("s1").isEmpty());
    }

    @Test
    void 超长主题名被钳制() {
        String longLabel = "这是一个非常非常长的主题名称用来验证长度钳制逻辑是否生效";
        store.appendOrExtend("s1", longLabel, 1, 1000L);
        String saved = String.valueOf(store.list("s1").get(0).get("label"));
        assertEquals(SessionTopicStore.MAX_LABEL_LEN, saved.length(), "主题名必须钳制到上限");
    }

    @Test
    void 删除会话清空轨迹() {
        store.appendOrExtend("s1", "主题A", 1, 1000L);
        store.delete("s1");
        assertTrue(store.list("s1").isEmpty());
    }

    @Test
    void 主题名清洗压空白与截断() {
        assertEquals("主题 A", SessionTopicStore.clampLabel("  主题   A  "));
        assertEquals("", SessionTopicStore.clampLabel(null));
        assertEquals("", SessionTopicStore.clampLabel(""));
    }
}
