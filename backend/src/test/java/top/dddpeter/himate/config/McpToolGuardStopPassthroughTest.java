package top.dddpeter.himate.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import top.dddpeter.himate.service.UserStoppedException;

/**
 * MCP 守卫必须让用户停止穿透，同时保留「失败改写为换路指引」的本职。
 *
 * <p>缺陷背景（2026-12-24 排查）：该守卫的 catch 原本对所有异常一律返回
 * {@code failure(换路指引)}，把 {@link UserStoppedException} 也吞成工具回执——
 * agent 循环于是继续跑（模型对着回执再组织一跳），停止语义失效。
 */
class McpToolGuardStopPassthroughTest {

    private static ToolExecutionRequest req(String name) {
        return ToolExecutionRequest.builder().id("c1").name(name).arguments("{}").build();
    }

    private static InvocationContext ctx() {
        return InvocationContext.builder()
                .invocationId(UUID.randomUUID())
                .interfaceName("HiMateAssistant")
                .methodName("chat")
                .methodArguments(List.of())
                .chatMemoryId("test-session")
                .invocationParameters(InvocationParameters.from(java.util.Map.of()))
                .timestamp(java.time.Instant.now())
                .build();
    }

    /** 抛指定异常的假 executor。 */
    private static ToolExecutor failing(RuntimeException toThrow) {
        return new ToolExecutor() {
            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest r, InvocationContext c) {
                throw toThrow;
            }

            @Override
            public String execute(ToolExecutionRequest r, Object memoryId) {
                throw toThrow;
            }
        };
    }

    @Test
    void 停止异常在executeWithContext路径穿透() {
        McpToolGuard guard = new McpToolGuard("mcp_tool", failing(new UserStoppedException()));

        assertThrows(UserStoppedException.class,
                () -> guard.executeWithContext(req("mcp_tool"), ctx()),
                "停止信号不能被改写成换路指引");
    }

    @Test
    void 停止异常在execute路径穿透() {
        McpToolGuard guard = new McpToolGuard("mcp_tool", failing(new UserStoppedException()));

        assertThrows(UserStoppedException.class, () -> guard.execute(req("mcp_tool"), "test-session"));
    }

    @Test
    void 包装在cause链里的停止异常同样穿透() {
        RuntimeException wrapped = new RuntimeException("outer", new UserStoppedException());
        McpToolGuard guard = new McpToolGuard("mcp_tool", failing(wrapped));

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> guard.executeWithContext(req("mcp_tool"), ctx()));
        assertSame(wrapped, thrown);
    }

    @Test
    void 普通工具失败仍改写为换路指引() {
        McpToolGuard guard = new McpToolGuard("mcp_tool",
                failing(new IllegalStateException("Connection refused: /127.0.0.1:8081")));

        ToolExecutionResult result = guard.executeWithContext(req("mcp_tool"), ctx());

        assertTrue(result.isError(), "普通失败应标 isError");
        assertTrue(result.resultText().contains("【工具调用失败】"), "应保留换路指引结构: " + result.resultText());
        assertTrue(result.resultText().contains("换路"), "指引文本应含换路提示: " + result.resultText());
    }

    @Test
    void 普通工具失败在execute路径同样改写() {
        McpToolGuard guard = new McpToolGuard("mcp_tool", failing(new IllegalStateException("boom")));

        String text = guard.execute(req("mcp_tool"), "test-session");

        assertFalse(text.isBlank());
        assertTrue(text.contains("【工具调用失败】"), "应保留换路指引结构: " + text);
        assertEquals(true, text.contains("boom"), "原因应带上原始错误: " + text);
    }
}
