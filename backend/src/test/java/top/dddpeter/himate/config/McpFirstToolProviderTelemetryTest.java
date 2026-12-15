package top.dddpeter.himate.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具 schema 字符量遥测单测：INFO 汇总行含 builtin/mcp/total 三段、60s 限频不刷屏。
 */
class McpFirstToolProviderTelemetryTest {

    private ListAppender<ILoggingEvent> appender;
    private Logger logger;
    private Level oldLevel;

    @BeforeEach
    void attachAppender() {
        logger = (Logger) LoggerFactory.getLogger(McpFirstToolProvider.class);
        oldLevel = logger.getLevel();
        logger.setLevel(Level.INFO);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        logger.detachAppender(appender);
        logger.setLevel(oldLevel);
    }

    private static AiServiceTool tool(String name, String description) {
        return AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name(name).description(description).build())
                .toolExecutor((req, mem) -> "ok")
                .build();
    }

    private static ToolProviderResult mcpResultOf(AiServiceTool... tools) {
        return ToolProviderResult.builder().addAll(List.of(tools)).build();
    }

    private long infoCount(String keyword) {
        return appender.list.stream()
                .filter(e -> e.getLevel() == Level.INFO && e.getFormattedMessage().contains(keyword))
                .count();
    }

    @Test
    void 首次调用产出单行汇总含三段() {
        McpManager manager = Mockito.mock(McpManager.class);
        ToolProvider current = Mockito.mock(ToolProvider.class);
        Mockito.when(manager.provider()).thenReturn(current);
        Mockito.when(current.provideTools(Mockito.any(ToolProviderRequest.class)))
                .thenReturn(mcpResultOf(tool("mcp_a", "MCP 工具 A"), tool("mcp_b", "MCP 工具 B")));
        McpFirstToolProvider provider = new McpFirstToolProvider(manager,
                List.of(new McpFirstToolProviderTelemetryTestBuiltin()));

        provider.provideTools(Mockito.mock(ToolProviderRequest.class));

        assertTrue(infoCount("toolSchemaChars") >= 1, "应产出汇总行");
        // 汇总行同时含 builtin=/mcp:/total= 三段
        assertTrue(appender.list.stream()
                .filter(e -> e.getFormattedMessage().contains("toolSchemaChars"))
                .anyMatch(e -> e.getFormattedMessage().contains("builtin=")
                        && e.getFormattedMessage().contains("mcp:")
                        && e.getFormattedMessage().contains("total=")));
    }

    @Test
    void 同一会话60秒内第二次调用不重复汇总() {
        McpManager manager = Mockito.mock(McpManager.class);
        ToolProvider current = Mockito.mock(ToolProvider.class);
        Mockito.when(manager.provider()).thenReturn(current);
        Mockito.when(current.provideTools(Mockito.any(ToolProviderRequest.class)))
                .thenReturn(mcpResultOf(tool("mcp_a", "A")));
        McpFirstToolProvider provider = new McpFirstToolProvider(manager,
                List.of(new McpFirstToolProviderTelemetryTestBuiltin()));

        ToolProviderRequest req = Mockito.mock(ToolProviderRequest.class);
        dev.langchain4j.invocation.InvocationContext ctx = Mockito.mock(dev.langchain4j.invocation.InvocationContext.class);
        Mockito.when(ctx.chatMemoryId()).thenReturn("session-t1");
        Mockito.when(req.invocationContext()).thenReturn(ctx);
        provider.provideTools(req);
        provider.provideTools(req);
        provider.provideTools(req);

        assertEquals(1, infoCount("toolSchemaChars"), "60s 限频：同会话只汇总一次");
    }

    /** 内置工具桩：仅提供规格（描述有内容，供字符量计算）。 */
    static class McpFirstToolProviderTelemetryTestBuiltin {
        @dev.langchain4j.agent.tool.Tool("内置演示工具")
        public String demo(@dev.langchain4j.agent.tool.P("参数") String p) {
            return p;
        }
    }
}
