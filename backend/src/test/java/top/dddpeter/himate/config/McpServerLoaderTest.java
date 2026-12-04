package top.dddpeter.himate.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * McpServerLoader 单测（R3 抽出的加载层）：mcp.json 解析默认值、过滤非法条目、
 * 用户级/项目级覆盖顺序、旧 yml 兼容。
 */
class McpServerLoaderTest {

    @TempDir
    Path tempDir;

    private McpServerLoader loader(Path user, Path project, MockEnvironment env) {
        return new McpServerLoader(new ObjectMapper(), env, user, project);
    }

    @Test
    void 解析mcpJson字段默认值() throws Exception {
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
        LinkedHashMap<String, McpServerLoader.ServerDef> defs =
                loader(file, tempDir.resolve("none.json"), new MockEnvironment()).load();

        assertEquals(3, defs.size());
        McpServerLoader.ServerDef weather = defs.get("weather");
        assertEquals("http://localhost:3002/mcp", weather.url());
        assertTrue(weather.enabled());
        assertEquals(60, weather.timeout().toSeconds());
        assertTrue(weather.headers().isEmpty());

        assertFalse(defs.get("off").enabled());

        McpServerLoader.ServerDef auth = defs.get("auth");
        assertEquals("http://localhost:3004/mcp", auth.url(), "url 需 trim");
        assertEquals(30, auth.timeout().toSeconds());
        assertEquals("Bearer x", auth.headers().get("Authorization"));
    }

    @Test
    void 缺url或stdio条目跳过() throws Exception {
        Path file = tempDir.resolve("mcp.json");
        Files.writeString(file, """
                {
                  "mcpServers": {
                    "stdio-entry": {"command": "npx", "args": ["-y", "some-server"]},
                    "http-entry": {"url": "http://localhost:3002/mcp"}
                  }
                }
                """);
        var defs = loader(file, tempDir.resolve("none.json"), new MockEnvironment()).load();
        assertEquals(1, defs.size());
        assertEquals("http-entry", defs.keySet().iterator().next());
    }

    @Test
    void 项目级同名覆盖用户级() throws Exception {
        Path userFile = tempDir.resolve("user.json");
        Files.writeString(userFile, """
                {"mcpServers": {"shared": {"url": "http://user/mcp"}, "onlyUser": {"url": "http://u/mcp"}}}
                """);
        Path projectFile = tempDir.resolve("project.json");
        Files.writeString(projectFile, """
                {"mcpServers": {"shared": {"url": "http://project/mcp"}}}
                """);
        var defs = loader(userFile, projectFile, new MockEnvironment()).load();
        assertEquals("http://project/mcp", defs.get("shared").url());
        assertEquals("http://u/mcp", defs.get("onlyUser").url());
    }

    @Test
    void 旧yml配置兼容且mcpJson同名优先() throws Exception {
        Path userFile = tempDir.resolve("user.json");
        Files.writeString(userFile, """
                {"mcpServers": {"search": {"url": "http://from-json/mcp", "enabled": true}}}
                """);
        MockEnvironment env = new MockEnvironment()
                .withProperty("mcp.servers.search.url", "http://from-yml/mcp")
                .withProperty("mcp.servers.search.enabled", "true")
                .withProperty("mcp.servers.database.url", "http://db/mcp")
                .withProperty("mcp.servers.database.enabled", "true");
        var defs = loader(userFile, tempDir.resolve("none.json"), env).load();

        assertEquals("http://from-json/mcp", defs.get("search").url());
        assertEquals("http://db/mcp", defs.get("database").url());
        assertTrue(defs.get("database").enabled());
    }

    @Test
    void 缺mcpServers对象时返回空() throws Exception {
        Path file = tempDir.resolve("mcp.json");
        Files.writeString(file, "{\"other\": 1}");
        assertTrue(loader(file, tempDir.resolve("none.json"), new MockEnvironment()).load().isEmpty());
    }

    @Test
    void 配置文件不存在不抛异常() {
        var defs = loader(tempDir.resolve("a.json"), tempDir.resolve("b.json"), new MockEnvironment()).load();
        assertTrue(defs.isEmpty());
        Map<String, String> paths = Map.of(
                "user", loader(tempDir.resolve("a.json"), tempDir.resolve("b.json"), new MockEnvironment()).userConfigPath().toString());
        assertTrue(paths.get("user").endsWith("a.json"));
    }
}
