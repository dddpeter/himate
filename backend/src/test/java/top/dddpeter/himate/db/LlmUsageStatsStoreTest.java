package top.dddpeter.himate.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用量统计落库与聚合单测：LLM 调用与工具调用两维度的写入、按天聚合、模型/工具排行、
 * 明细分页、环形修剪（KEEP_ROWS）与容错（错误摘要截断）。
 */
class LlmUsageStatsStoreTest {

    @TempDir
    Path tempDir;

    private LlmUsageStatsStore newStore() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new LlmUsageStatsStore(jdbc);
    }

    private static long asLong(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }

    @Test
    void LLM调用落库与指标聚合() {
        LlmUsageStatsStore store = newStore();
        store.recordLlmCall(new LlmUsageStatsStore.LlmCallRecord(
                "p1", "智谱", "openai", "glm-5", true, "high", 1500L,
                1000L, 500L, 700L, 300L, 1500L, true, null));
        store.recordLlmCall(new LlmUsageStatsStore.LlmCallRecord(
                "p1", "智谱", "openai", "glm-5", false, "none", 800L,
                200L, 50L, null, null, 250L, false, "连接超时"));

        Map<String, Object> m = store.llmMetrics(0L);
        assertEquals(2, asLong(m.get("calls")));
        assertEquals(1, asLong(m.get("fails")));
        assertEquals(1200, asLong(m.get("in_tokens")));
        assertEquals(550, asLong(m.get("out_tokens")));
        assertEquals(700, asLong(m.get("cached_tokens")));
        assertEquals(300, asLong(m.get("reasoning_tokens")));
        assertEquals(1, asLong(m.get("thinking_on")));
        assertTrue(asLong(m.get("avg_ms")) > 0);
        assertEquals(1500, asLong(m.get("max_ms")));
    }

    @Test
    void 工具调用落库与排行聚合() {
        LlmUsageStatsStore store = newStore();
        store.recordToolCall("s1", "shell", null, 120L, true, null);
        store.recordToolCall("s1", "shell", null, 300L, false, "命令超限");
        store.recordToolCall("s1", "webSearch", "fetch", 450L, true, null);

        Map<String, Object> m = store.toolMetrics(0L);
        assertEquals(3, asLong(m.get("calls")));
        assertEquals(1, asLong(m.get("fails")));

        List<Map<String, Object>> ranking = store.toolRanking(0L, 10);
        assertEquals(2, ranking.size(), "shell+fetch 两行（同名聚合）");
        assertEquals("shell", ranking.get(0).get("tool"));
        assertEquals(2, asLong(ranking.get(0).get("calls")));
        assertEquals(1, asLong(ranking.get(0).get("fails")));
        assertNull(ranking.get(0).get("mcp_server"), "内置工具 server 为 NULL");
        assertEquals("fetch", ranking.get(1).get("mcp_server"));
        assertEquals(450, asLong(ranking.get(1).get("max_ms")));
    }

    @Test
    void 按天趋势与模型提供商聚合() {
        LlmUsageStatsStore store = newStore();
        store.recordLlmCall(new LlmUsageStatsStore.LlmCallRecord(
                "p1", "智谱", "openai", "glm-5", true, "low", 100L,
                100L, 10L, null, null, 110L, true, null));
        store.recordLlmCall(new LlmUsageStatsStore.LlmCallRecord(
                "p2", "Anthropic", "anthropic", "claude", false, null, 200L,
                500L, 20L, 300L, null, 520L, true, null));

        List<Map<String, Object>> trend = store.llmTrendByDay(0L);
        assertEquals(1, trend.size(), "同一天聚合为一行");
        assertEquals(600, asLong(trend.get(0).get("in_tokens")));

        List<Map<String, Object>> byModel = store.llmByModel(0L, 8);
        assertEquals(2, byModel.size());

        List<Map<String, Object>> byProvider = store.llmByProvider(0L);
        assertEquals(2, byProvider.size());
        assertEquals(300, asLong(byProvider.get(1).get("cached_tokens")));

        List<Map<String, Object>> effort = store.effortSplit(0L);
        assertEquals(2, effort.size(), "low+null 两组");
        // 同 calls 排序不定，按内容断言：一行 thinking=1(effort=low)，一行 thinking=0(effort=NULL)
        assertTrue(effort.stream().anyMatch(r -> asLong(r.get("thinking_on")) == 1 && "low".equals(r.get("effort"))));
        assertTrue(effort.stream().anyMatch(r -> asLong(r.get("thinking_on")) == 0 && r.get("effort") == null));
    }

    @Test
    void 范围过滤与明细分页() {
        LlmUsageStatsStore store = newStore();
        for (int i = 0; i < 5; i++) {
            store.recordToolCall("s1", "t" + i, null, 10L, true, null);
        }
        List<Map<String, Object>> page = store.toolCalls(0L, 2, 0);
        assertEquals(2, page.size());
        List<Map<String, Object>> page2 = store.toolCalls(0L, 2, 2);
        assertEquals(2, page2.size());
        // 时间倒序：第一页首行是最新的 t4
        assertEquals("t4", page.get(0).get("tool_name"));

        // 未来窗口过滤：fromTs 在未来，查不到数据
        long future = System.currentTimeMillis() + 24L * 3600 * 1000;
        assertTrue(store.toolCalls(future, 10, 0).isEmpty());
        assertTrue(store.llmCalls(future, 10, 0).isEmpty());
        assertNotNull(store.llmMetrics(future));
        assertEquals(0, asLong(store.llmMetrics(future).get("calls")));
    }

    @Test
    void 错误摘要截断与容错() {
        LlmUsageStatsStore store = newStore();
        String longError = "x".repeat(LlmUsageStatsStore.MAX_ERROR + 100);
        store.recordToolCall("s1", "shell", null, 10L, false, longError);
        store.recordLlmCall(new LlmUsageStatsStore.LlmCallRecord(
                "p1", null, "openai", "m", false, "none", 10L,
                null, null, null, null, null, false, longError));

        Map<String, Object> row = store.toolCalls(0L, 1, 0).get(0);
        String err = (String) row.get("error");
        assertEquals(LlmUsageStatsStore.MAX_ERROR, err.length());
        Map<String, Object> llmRow = store.llmCalls(0L, 1, 0).get(0);
        assertEquals(LlmUsageStatsStore.MAX_ERROR, ((String) llmRow.get("error")).length());
        assertNull(llmRow.get("input_tokens"), "token null 保留 NULL 语义");
    }

    @Test
    void 最早数据点() {
        LlmUsageStatsStore store = newStore();
        assertNull(store.earliestTs(), "空表返回 null");
        store.recordToolCall("s1", "shell", null, 5L, true, null);
        Long earliest = store.earliestTs();
        assertNotNull(earliest);
        assertTrue(earliest <= System.currentTimeMillis());
    }

    @Test
    void P95耗时最近邻秩与空表() {
        LlmUsageStatsStore store = newStore();
        assertNull(store.llmP95Ms(0L), "空表无 P95");
        assertNull(store.toolP95Ms(0L), "空表无 P95");

        // 20 个递增耗时 100..2000（步长 100）：rank=ceil(20*0.95)=19 → 第 19 小 = 1900
        for (int i = 1; i <= 20; i++) {
            store.recordToolCall("s1", "shell", null, i * 100L, true, null);
        }
        assertEquals(1900L, store.toolP95Ms(0L));

        // 2 行时 rank=ceil(1.9)=2 → 第 2 小 = 800
        store.recordLlmCall(new LlmUsageStatsStore.LlmCallRecord(
                "p1", "智谱", "openai", "glm-5", false, "none", 500L,
                null, null, null, null, null, true, null));
        store.recordLlmCall(new LlmUsageStatsStore.LlmCallRecord(
                "p1", "智谱", "openai", "glm-5", false, "none", 800L,
                null, null, null, null, null, true, null));
        assertEquals(800L, store.llmP95Ms(0L));

        // 未来窗口无数据
        long future = System.currentTimeMillis() + 24L * 3600 * 1000;
        assertNull(store.toolP95Ms(future));
    }
}
