package top.dddpeter.himate.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * McpConfig 配置解析单测：mcp.json 合并加载、disabled 过滤、旧 yml 兼容。
 */
class McpConfigTest {

    @TempDir
    Path tempDir;

    @Test
    void 解析mcpJson字段默认值() throws Exception {
        McpConfig config = new McpConfig();
        var defs = new LinkedHashMap<String, McpConfig.ServerDef>();
        Path file = tempDir.resolve("mcp.json");
        Files.writeString(file, """
                {
                  "mcpServers": {
                    "weather": {"url": "http://localhost:3002/mcp"},
                    "off": {"url": "http://localhost:3003/mcp", "enabled": false},
                    "auth": {"url": " http://localhost:3004/mcp ", "timeout": 30, "headers": {"Authorization": "Bearer x"}}
                  }
                }
                """);
        var method = McpConfig.class.getDeclaredMethod("loadJsonConfig",
                ObjectMapper.class, Path.class, LinkedHashMap.class);
        method.setAccessible(true);
        method.invoke(config, new ObjectMapper(), file, defs);

        assertEquals(3, defs.size());
        McpConfig.ServerDef weather = defs.get("weather");
        assertEquals("http://localhost:3002/mcp", weather.url());
        assertTrue(weather.enabled());
        assertEquals(60, weather.timeout().toSeconds());
        assertTrue(weather.headers().isEmpty());

        assertFalse(defs.get("off").enabled());

        McpConfig.ServerDef auth = defs.get("auth");
        assertEquals("http://localhost:3004/mcp", auth.url());
        assertEquals(30, auth.timeout().toSeconds());
        assertEquals("Bearer x", auth.headers().get("Authorization"));
    }

    @Test
    void 缺url或非http条目跳过() throws Exception {
        McpConfig config = new McpConfig();
        var defs = new LinkedHashMap<String, McpConfig.ServerDef>();
        Path file = tempDir.resolve("mcp.json");
        Files.writeString(file, """
                {
                  "mcpServers": {
                    "stdio-entry": {"command": "npx", "args": ["-y", "some-server"]},
                    "http-entry": {"url": "http://localhost:3002/mcp"}
                  }
                }
                """);
        var method = McpConfig.class.getDeclaredMethod("loadJsonConfig",
                ObjectMapper.class, Path.class, LinkedHashMap.class);
        method.setAccessible(true);
        method.invoke(config, new ObjectMapper(), file, defs);

        assertEquals(1, defs.size());
        assertEquals("http-entry", defs.keySet().iterator().next());
    }

    @Test
    void 旧yml配置兼容且mcpJson同名优先() throws Exception {
        McpConfig config = new McpConfig();
        var defs = new LinkedHashMap<String, McpConfig.ServerDef>();
        defs.put("search", new McpConfig.ServerDef("search", "http://from-json/mcp", true,
                java.time.Duration.ofSeconds(60), java.util.Map.of()));

        MockEnvironment env = new MockEnvironment()
                .withProperty("mcp.servers.search.url", "http://from-yml/mcp")
                .withProperty("mcp.servers.search.enabled", "true")
                .withProperty("mcp.servers.database.url", "http://db/mcp")
                .withProperty("mcp.servers.database.enabled", "true");
        var method = McpConfig.class.getDeclaredMethod("loadLegacyYml",
                org.springframework.core.env.Environment.class, LinkedHashMap.class);
        method.setAccessible(true);
        method.invoke(config, env, defs);

        assertEquals("http://from-json/mcp", defs.get("search").url());
        assertEquals("http://db/mcp", defs.get("database").url());
        assertTrue(defs.get("database").enabled());
    }
}
