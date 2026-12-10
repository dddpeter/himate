package top.dddpeter.himate.config;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * McpFirstToolProvider 单测：MCP 与内置工具同名时 MCP 优先（内置被遮蔽）、异名共存、
 * 无 MCP 时全量内置、热重载后即时用新 provider、内置保护名单反向豁免（搜索除外）。
 */
class McpFirstToolProviderTest {

    /** 测试内建工具桩：read_file 与 MCP 场景同名，write_file 仅内置独有。 */
    static class DemoTools {
        @Tool("内置版读取文件")
        public String read_file(@P("路径") String path) {
            return "builtin:" + path;
        }

        @Tool("内置版写文件")
        public String write_file(@P("路径") String path, @P("内容") String content) {
            return "ok";
        }
    }

    /** 搜索豁免测试桩：webSearch 与 MCP 场景同名（内置保护名单用）。 */
    static class SearchDemoTools {
        @Tool("内置版搜索")
        public String webSearch(@P("关键词") String query) {
            return "builtin-search:" + query;
        }
    }

    private static ToolProviderRequest request() {
        return mock(ToolProviderRequest.class);
    }

    private static AiServiceTool tool(String name, String description, ToolExecutor executor) {
        return dev.langchain4j.service.tool.AiServiceTool.builder()
                .toolSpecification(ToolSpecification.builder().name(name).description(description).build())
                .toolExecutor(executor)
                .build();
    }

    private static Map<String, AiServiceTool> byName(ToolProviderResult result) {
        return result.aiServiceTools().stream()
                .collect(Collectors.toMap(AiServiceTool::name, t -> t, (a, b) -> a));
    }

    @Test
    void 没有可用provider时返回全量内置工具() {
        McpManager manager = mock(McpManager.class);
        when(manager.provider()).thenReturn(null);
        McpFirstToolProvider provider = new McpFirstToolProvider(manager, List.of(new DemoTools()));

        ToolProviderResult result = provider.provideTools(request());

        Map<String, AiServiceTool> tools = byName(result);
        assertEquals(2, tools.size());
        assertTrue(tools.containsKey("read_file"));
        assertTrue(tools.containsKey("write_file"));
        assertEquals("内置版读取文件", tools.get("read_file").toolSpecification().description());
    }

    @Test
    void mcp结果为null时返回全量内置工具() {
        McpManager manager = mock(McpManager.class);
        ToolProvider current = mock(ToolProvider.class);
        when(manager.provider()).thenReturn(current);
        when(current.provideTools(org.mockito.ArgumentMatchers.any(ToolProviderRequest.class))).thenReturn(null);
        McpFirstToolProvider provider = new McpFirstToolProvider(manager, List.of(new DemoTools()));

        Map<String, AiServiceTool> tools = byName(provider.provideTools(request()));
        assertEquals(2, tools.size());
    }

    @Test
    void 同名工具mcp优先且遮蔽内置版本() {
        ToolExecutor mcpExecutor = (ToolExecutionRequest req, Object mem) -> "mcp-result";
        ToolProviderResult mcpResult = ToolProviderResult.builder()
                .add(tool("read_file", "MCP 版读取文件", mcpExecutor))
                .add(tool("web_search", "MCP 搜索", (req, mem) -> "mcp-search"))
                .build();
        McpManager manager = mock(McpManager.class);
        ToolProvider current = mock(ToolProvider.class);
        when(manager.provider()).thenReturn(current);
        when(current.provideTools(org.mockito.ArgumentMatchers.any(ToolProviderRequest.class)))
                .thenReturn(mcpResult);
        McpFirstToolProvider provider = new McpFirstToolProvider(manager, List.of(new DemoTools()));

        Map<String, AiServiceTool> tools = byName(provider.provideTools(request()));

        // read_file 同名：只出现一次，规格来自 MCP；执行器双层包装——外层重复调用熔断
        // （ToolRepetitionGuard），内层失败守卫（McpToolGuard），见各自类注释
        assertEquals(3, tools.size());
        assertEquals("MCP 版读取文件", tools.get("read_file").toolSpecification().description());
        ToolExecutor readExecutor = tools.get("read_file").toolExecutor();
        assertInstanceOf(ToolRepetitionGuard.class, readExecutor);
        assertInstanceOf(McpToolGuard.class,
                assertInstanceOf(ToolRepetitionGuard.class, readExecutor).delegate());
        // write_file 内置独有：保留，同样包熔断
        assertEquals("内置版写文件", tools.get("write_file").toolSpecification().description());
        assertInstanceOf(ToolRepetitionGuard.class, tools.get("write_file").toolExecutor());
    }

    @Test
    void 热重载后即时使用新provider的工具() {
        McpManager manager = mock(McpManager.class);
        ToolProvider old = mock(ToolProvider.class);
        ToolProvider next = mock(ToolProvider.class);
        when(manager.provider()).thenReturn(old, next);
        when(old.provideTools(org.mockito.ArgumentMatchers.any(ToolProviderRequest.class))).thenReturn(null);
        ToolProviderResult newResult = ToolProviderResult.builder()
                .add(tool("fresh_tool", "重载后的新工具", (req, mem) -> "fresh"))
                .build();
        when(next.provideTools(org.mockito.ArgumentMatchers.any(ToolProviderRequest.class))).thenReturn(newResult);
        McpFirstToolProvider provider = new McpFirstToolProvider(manager, List.of(new DemoTools()));

        provider.provideTools(request());
        Map<String, AiServiceTool> tools = byName(provider.provideTools(request()));

        assertTrue(tools.containsKey("fresh_tool"), "重载后新工具应出现");
        assertTrue(tools.containsKey("read_file"), "内置工具仍应保留");
    }

    @Test
    void 搜索同名时内置保护名单反向豁免() {
        // 2026-12-10 定案：MCP 工具优先于内置的，但搜索工具除外——内置 webSearch 带
        // 预算守卫与降级指引，同名 MCP 工具被剔除、内置版本胜出
        ToolProviderResult mcpResult = ToolProviderResult.builder()
                .add(tool("webSearch", "MCP 版搜索", (req, mem) -> "mcp-search"))
                .build();
        McpManager manager = mock(McpManager.class);
        ToolProvider current = mock(ToolProvider.class);
        when(manager.provider()).thenReturn(current);
        when(current.provideTools(org.mockito.ArgumentMatchers.any(ToolProviderRequest.class)))
                .thenReturn(mcpResult);
        McpFirstToolProvider provider = new McpFirstToolProvider(manager,
                List.of(new SearchDemoTools()), Set.of("webSearch"));

        Map<String, AiServiceTool> tools = byName(provider.provideTools(request()));

        assertEquals(1, tools.size());
        assertEquals("内置版搜索", tools.get("webSearch").toolSpecification().description());
        // 内置胜出版本只包重复调用熔断，不再有 McpToolGuard 内层
        assertInstanceOf(ToolRepetitionGuard.class, tools.get("webSearch").toolExecutor());
    }

    @Test
    void 保护名单外同名仍mcp优先() {
        ToolProviderResult mcpResult = ToolProviderResult.builder()
                .add(tool("webSearch", "MCP 版搜索", (req, mem) -> "mcp-search"))
                .build();
        McpManager manager = mock(McpManager.class);
        ToolProvider current = mock(ToolProvider.class);
        when(manager.provider()).thenReturn(current);
        when(current.provideTools(org.mockito.ArgumentMatchers.any(ToolProviderRequest.class)))
                .thenReturn(mcpResult);
        // 不传保护名单（旧构造器）：同名 MCP 版本照旧胜出
        McpFirstToolProvider provider = new McpFirstToolProvider(manager, List.of(new SearchDemoTools()));

        Map<String, AiServiceTool> tools = byName(provider.provideTools(request()));

        assertEquals(1, tools.size());
        assertEquals("MCP 版搜索", tools.get("webSearch").toolSpecification().description());
        assertInstanceOf(McpToolGuard.class,
                assertInstanceOf(ToolRepetitionGuard.class, tools.get("webSearch").toolExecutor()).delegate());
    }
}
