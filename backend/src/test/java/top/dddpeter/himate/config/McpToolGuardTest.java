package top.dddpeter.himate.config;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * McpToolGuard 单测：正常结果透传、异常改写为带指引的结构化错误、
 * 超时标记（isError=false）改写为显式错误、execute() 路径兜底。
 */
class McpToolGuardTest {

    private static final ToolExecutionRequest REQUEST =
            ToolExecutionRequest.builder().id("1").name("mcp_demo").arguments("{}").build();

    private static InvocationContext context() {
        return InvocationContext.builder()
                .invocationId(UUID.randomUUID())
                .timestampNow()
                .build();
    }

    /** 固定返回值桩：execute 与 executeWithContext 均返回同一结果。 */
    private static ToolExecutor fixed(ToolExecutionResult result) {
        return new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest req, Object mem) {
                return result.resultText();
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest req, InvocationContext ctx) {
                return result;
            }
        };
    }

    /** 固定抛错桩：两条执行路径都抛同一异常。 */
    private static ToolExecutor failing(RuntimeException e) {
        return new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest req, Object mem) {
                throw e;
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest req, InvocationContext ctx) {
                throw e;
            }
        };
    }

    @Test
    void 正常结果原样透传() {
        ToolExecutionResult original = ToolExecutionResult.builder().resultText("ok-data").build();
        ToolExecutionResult result = new McpToolGuard("mcp_demo", fixed(original)).executeWithContext(REQUEST, context());

        assertSame(original, result);
        assertFalse(result.isError());
        assertEquals("ok-data", result.resultText());
    }

    @Test
    void 异常改写为带重试指引的结构化错误() {
        ToolExecutor delegate = failing(new IllegalStateException("Connection refused: /127.0.0.1:8081"));
        ToolExecutionResult result = new McpToolGuard("mcp_demo", delegate).executeWithContext(REQUEST, context());

        assertAll(
                () -> assertTrue(result.isError()),
                () -> assertTrue(result.resultText().contains("mcp_demo")),
                () -> assertTrue(result.resultText().contains("Connection refused: /127.0.0.1:8081")),
                () -> assertTrue(result.resultText().contains("改用其他工具")),
                () -> assertTrue(result.resultText().contains("向用户如实说明")));
    }

    @Test
    void 超时标记改写为显式错误() {
        // langchain4j-mcp 超时返回 isError=false 的普通文本（标记串由 McpManager 配置）
        ToolExecutor delegate = fixed(ToolExecutionResult.builder().resultText(McpToolGuard.TIMEOUT_MARKER).build());
        ToolExecutionResult result = new McpToolGuard("mcp_demo", delegate).executeWithContext(REQUEST, context());

        assertAll(
                () -> assertTrue(result.isError(), "超时应被改写为显式错误"),
                () -> assertTrue(result.resultText().contains("调用超时")),
                () -> assertTrue(result.resultText().contains("mcp_demo")));
    }

    @Test
    void cause链取根因消息() {
        ToolExecutor delegate = failing(new RuntimeException("外层包装", new IllegalArgumentException("根因：bad config")));
        ToolExecutionResult result = new McpToolGuard("mcp_demo", delegate).executeWithContext(REQUEST, context());

        assertTrue(result.resultText().contains("根因：bad config"));
    }

    @Test
    void execute路径异常返回指引文本() {
        String text = new McpToolGuard("mcp_demo", failing(new IllegalStateException("server down"))).execute(REQUEST, "mem-1");

        assertAll(
                () -> assertTrue(text.contains("mcp_demo")),
                () -> assertTrue(text.contains("server down")),
                () -> assertTrue(text.contains("改用其他工具")));
    }
}
