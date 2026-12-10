package top.dddpeter.himate.config;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.LlmUsageStatsStore;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具统计装饰器单测：成败口径（isError / 超时标记 / 异常）、MCP server 归属、
 * sessionId 透传、异常透传不吞、无 store 纯透传。
 */
class ToolCallStatsExecutorTest {

    @TempDir
    Path tempDir;

    private LlmUsageStatsStore newStore() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new LlmUsageStatsStore(jdbc);
    }

    private static ToolExecutionRequest request(String name) {
        return ToolExecutionRequest.builder().id("call-1").name(name).arguments("{}").build();
    }

    private static InvocationContext context(Object memoryId) {
        return InvocationContext.builder()
                .interfaceName("HiMateAssistant")
                .methodName("chat")
                .methodArguments(List.of())
                .chatMemoryId(memoryId)
                .invocationId(UUID.randomUUID())
                .build();
    }

    private static long asLong(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }

    @Test
    void 成功调用落库_内置工具server为空() {
        LlmUsageStatsStore store = newStore();
        ToolExecutor real = (req, memoryId) -> "done";
        var executor = new ToolCallStatsExecutor("shell", null, real, store);

        executor.executeWithContext(request("shell"), context("s1"));

        List<Map<String, Object>> rows = store.toolCalls(0L, 10, 0);
        assertEquals(1, rows.size());
        assertEquals("shell", rows.get(0).get("tool_name"));
        assertNull(rows.get(0).get("mcp_server"));
        assertEquals("s1", rows.get(0).get("session_id"));
        assertEquals(1, rows.get(0).get("success"));
    }

    @Test
    void isError记失败_超时标记记失败() {
        LlmUsageStatsStore store = newStore();
        // isError=true 需 override executeWithContext（接口唯一抽象方法是 String execute）
        ToolExecutor failing = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest req, Object memoryId) {
                return "boom";
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest req, InvocationContext ctx) {
                return ToolExecutionResult.builder().resultText("boom").isError(true).build();
            }
        };
        // MCP 超时走 isError=false 的普通文本（见 McpToolGuard 类注）
        ToolExecutor timeout = (req, memoryId) -> McpToolGuard.TIMEOUT_MARKER + " 后端无响应";
        var execFail = new ToolCallStatsExecutor("fetch", "fetch-server", failing, store);
        var execTimeout = new ToolCallStatsExecutor("fetch", "fetch-server", timeout, store);

        execFail.executeWithContext(request("fetch"), context("s1"));
        execTimeout.executeWithContext(request("fetch"), context("s1"));

        List<Map<String, Object>> rows = store.toolCalls(0L, 10, 0);
        assertEquals(2, rows.size());
        assertEquals("fetch-server", rows.get(0).get("mcp_server"));
        assertEquals(0, rows.get(0).get("success"));
        assertEquals(0, rows.get(1).get("success"), "超时文本标记 → 失败");
        // 两行 ts 同秒，倒序内相对次序不定；按内容区分：失败行 error=boom，超时行 error 含标记
        String err0 = (String) rows.get(0).get("error");
        String err1 = (String) rows.get(1).get("error");
        assertTrue(err0.contains("boom") || err1.contains("boom"));
        assertTrue(err0.contains(McpToolGuard.TIMEOUT_MARKER) || err1.contains(McpToolGuard.TIMEOUT_MARKER));
    }

    @Test
    void 异常透传且记失败() {
        LlmUsageStatsStore store = newStore();
        ToolExecutor throwing = (req, memoryId) -> {
            throw new IllegalStateException("连接拒绝");
        };
        var executor = new ToolCallStatsExecutor("shell", null, throwing, store);

        assertThrows(IllegalStateException.class,
                () -> executor.executeWithContext(request("shell"), context("s1")));

        Map<String, Object> row = store.toolCalls(0L, 1, 0).get(0);
        assertEquals(0, row.get("success"));
        assertTrue(((String) row.get("error")).contains("连接拒绝"));
        assertTrue(asLong(row.get("duration_ms")) >= 0);
    }

    @Test
    void 无store时纯透传() {
        ToolExecutor real = (req, memoryId) -> "ok";
        var executor = new ToolCallStatsExecutor("shell", null, real, null);
        assertEquals("ok",
                executor.executeWithContext(request("shell"), context("s1")).resultText());
    }

    @Test
    void memoryId非字符串时转字符串() {
        LlmUsageStatsStore store = newStore();
        ToolExecutor real = (req, memoryId) -> "ok";
        var executor = new ToolCallStatsExecutor("shell", null, real, store);
        executor.executeWithContext(request("shell"), context(12345L));
        assertEquals("12345", store.toolCalls(0L, 1, 0).get(0).get("session_id"));
    }
}
