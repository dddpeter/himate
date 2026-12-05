package top.dddpeter.himate.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * McpConfigStore 单测：粘贴文本多格式解析、stdio 跳过、预览不落盘、
 * 合并写入保留其他字段、删除只动目标文件。
 */
class McpConfigStoreTest {

    @TempDir
    Path tempDir;

    private McpConfigStore store() {
        return new McpConfigStore(new ObjectMapper(),
                tempDir.resolve("user/mcp.json"),
                tempDir.resolve("project/mcp.json"));
    }

    @Test
    void 解析标准mcpServers片段_含stdio条目() {
        String raw = """
                这是 Claude Desktop 的配置：
                {
                  "mcpServers": {
                    "weather": {"url": "http://localhost:3002/mcp", "timeout": 30},
                    "stdio": {"command": "npx", "args": ["-y", "x"]},
                    "bad-name!": {"url": "http://localhost:3003/mcp"},
                    "ftp": {"url": "ftp://localhost/x"},
                    "no-url": {"enabled": true}
                  }
                }
                """;
        List<McpConfigStore.Parsed> parsed = store().parse(raw);

        assertEquals(5, parsed.size());
        McpConfigStore.Parsed weather = parsed.get(0);
        assertEquals("weather", weather.name());
        assertEquals("http", weather.type());
        assertEquals("http://localhost:3002/mcp", weather.url());
        assertEquals(null, weather.skipReason());
        assertEquals(30, weather.config().path("timeout").asInt());
        assertFalse(weather.config().has("command"), "远程条目的 stdio 字段应被剔除");
        assertEquals("http", weather.config().path("type").asText(), "远程条目补显式 type");

        McpConfigStore.Parsed stdio = parsed.get(1);
        assertEquals("stdio", stdio.type());
        assertEquals(null, stdio.skipReason(), "带 command 的条目按 stdio 支持");
        assertEquals("npx", stdio.config().path("command").asText());
        assertEquals("x", stdio.config().path("args").get(1).asText());

        Map<String, String> reasons = parsed.stream()
                .filter(p -> p.skipReason() != null)
                .collect(java.util.stream.Collectors.toMap(McpConfigStore.Parsed::name, McpConfigStore.Parsed::skipReason));
        assertTrue(reasons.get("bad-name!").contains("名称"));
        assertTrue(reasons.get("ftp").contains("http"));
        assertTrue(reasons.get("no-url").contains("url 或 command"));
    }

    @Test
    void stdio导入写回并可被加载器读回() throws Exception {
        McpConfigStore store = store();
        Path userFile = store.configPath(McpConfigStore.Target.USER);
        Files.createDirectories(userFile.getParent());

        store.importServers("""
                {"mcpServers": {"fetch": {"command": "uvx", "args": ["mcp-server-fetch"], "env": {"A": "b"}}}}
                """, McpConfigStore.Target.USER, true);

        com.fasterxml.jackson.databind.JsonNode saved = new ObjectMapper().readTree(userFile.toFile());
        com.fasterxml.jackson.databind.JsonNode fetch = saved.path("mcpServers").path("fetch");
        assertEquals("stdio", fetch.path("type").asText());
        assertEquals("uvx", fetch.path("command").asText());
        assertEquals("mcp-server-fetch", fetch.path("args").get(0).asText());
        assertEquals("b", fetch.path("env").path("A").asText());

        var defs = new McpServerLoader(new ObjectMapper(),
                new org.springframework.mock.env.MockEnvironment(), userFile, tempDir.resolve("none.json")).load();
        assertEquals(java.util.List.of("uvx", "mcp-server-fetch"), defs.get("fetch").command());
        assertTrue(defs.get("fetch").envInherit());
    }

    @Test
    void 支持裸映射与单个server对象() {
        McpConfigStore store = store();
        assertEquals(2, store.parse("""
                {"a": {"url": "http://a/mcp"}, "b": {"serverUrl": "https://b/mcp"}}
                """).size());
        List<McpConfigStore.Parsed> single = store.parse("""
                {"name": "solo", "url": "http://solo/mcp"}
                """);
        assertEquals(1, single.size());
        assertEquals("solo", single.get(0).name());
    }

    @Test
    void 无JSON对象时报错() {
        assertThrows(IllegalArgumentException.class, () -> store().parse("随便一段文字"));
        assertThrows(IllegalArgumentException.class, () -> store().parse("{\"mcpServers\":{}}"));
        assertThrows(IllegalArgumentException.class, () -> store().parse(""));
    }

    @Test
    void 预览不落盘并区分新增替换跳过() throws Exception {
        McpConfigStore store = store();
        Path userFile = store.configPath(McpConfigStore.Target.USER);
        Files.createDirectories(userFile.getParent());
        Files.writeString(userFile, """
                {"mcpServers": {"weather": {"url": "http://old/mcp"}}, "custom": 1}
                """);

        McpConfigStore.Result preview = store.preview("""
                {"mcpServers": {
                   "weather": {"url": "http://new/mcp"},
                   "search": {"url": "http://search/mcp"},
                   "stdio": {"command": "x"}
                }}
                """, McpConfigStore.Target.USER, true);

        assertEquals(2, preview.addCount(), "search 与 stdio 均为新增");
        assertEquals(1, preview.replaceCount());
        assertEquals(0, preview.skipCount());
        assertEquals("stdio", preview.entries().stream()
                .filter(e -> "stdio".equals(e.name())).findFirst().orElseThrow().type());
        assertTrue(Files.readString(userFile).contains("http://old/mcp"), "预览不得改写文件");
        assertFalse(Files.exists(store.configPath(McpConfigStore.Target.PROJECT)));
    }

    @Test
    void 导入合并写入且保留其他顶层字段() throws Exception {
        McpConfigStore store = store();
        Path userFile = store.configPath(McpConfigStore.Target.USER);
        Files.createDirectories(userFile.getParent());
        Files.writeString(userFile, """
                {"mcpServers": {"weather": {"url": "http://old/mcp"}}, "custom": 1}
                """);

        McpConfigStore.Result result = store.importServers("""
                {"mcpServers": {
                   "weather": {"url": "http://new/mcp", "headers": {"X": "1"}},
                   "search": {"url": "http://search/mcp"}
                }}
                """, McpConfigStore.Target.USER, true);

        assertEquals(1, result.addCount());
        assertEquals(1, result.replaceCount());
        com.fasterxml.jackson.databind.JsonNode saved = new ObjectMapper().readTree(userFile.toFile());
        assertEquals(1, saved.path("custom").asInt(), "未知顶层字段保留");
        assertEquals("http://new/mcp", saved.path("mcpServers").path("weather").path("url").asText());
        assertEquals("1", saved.path("mcpServers").path("weather").path("headers").path("X").asText());
        assertEquals("http://search/mcp", saved.path("mcpServers").path("search").path("url").asText());

        // 加载器能读回新配置
        var defs = new McpServerLoader(new ObjectMapper(),
                new org.springframework.mock.env.MockEnvironment(), userFile, tempDir.resolve("none.json")).load();
        assertEquals(2, defs.size());
        assertTrue(defs.get("search").source().endsWith("mcp.json"));
    }

    @Test
    void 冲突不覆盖时跳过并提示() throws Exception {
        McpConfigStore store = store();
        Path userFile = store.configPath(McpConfigStore.Target.USER);
        Files.createDirectories(userFile.getParent());
        Files.writeString(userFile, """
                {"mcpServers": {"weather": {"url": "http://old/mcp"}}}
                """);

        McpConfigStore.Result result = store.importServers("""
                {"mcpServers": {"weather": {"url": "http://new/mcp"}}}
                """, McpConfigStore.Target.USER, false);

        assertEquals(0, result.addCount());
        assertEquals(0, result.replaceCount());
        assertEquals(1, result.skipCount());
        assertTrue(Files.readString(userFile).contains("http://old/mcp"));
    }

    @Test
    void 导入用户级时提示项目级同名覆盖() throws Exception {
        McpConfigStore store = store();
        Path projectFile = store.configPath(McpConfigStore.Target.PROJECT);
        Files.createDirectories(projectFile.getParent());
        Files.writeString(projectFile, """
                {"mcpServers": {"weather": {"url": "http://project/mcp"}}}
                """);

        McpConfigStore.Result result = store.preview("""
                {"mcpServers": {"weather": {"url": "http://user/mcp"}}}
                """, McpConfigStore.Target.USER, true);

        assertEquals(1, result.warnings().size());
        assertTrue(result.warnings().get(0).contains("项目级"));
    }

    @Test
    void 启停只改enabled并保留其他字段() throws Exception {
        McpConfigStore store = store();
        Path userFile = store.configPath(McpConfigStore.Target.USER);
        Files.createDirectories(userFile.getParent());
        Files.writeString(userFile, """
                {"mcpServers": {"weather": {"url": "http://weather/mcp", "timeout": 30,
                 "headers": {"X": "1"}, "enabled": true}}}
                """);

        assertTrue(store.setEnabled("weather", McpConfigStore.Target.USER, false));
        com.fasterxml.jackson.databind.JsonNode saved = new ObjectMapper().readTree(userFile.toFile());
        com.fasterxml.jackson.databind.JsonNode weather = saved.path("mcpServers").path("weather");
        assertFalse(weather.path("enabled").asBoolean(true));
        assertEquals("http://weather/mcp", weather.path("url").asText());
        assertEquals(30, weather.path("timeout").asInt());
        assertEquals("1", weather.path("headers").path("X").asText());

        assertTrue(store.setEnabled("weather", McpConfigStore.Target.USER, true));
        saved = new ObjectMapper().readTree(userFile.toFile());
        assertTrue(saved.path("mcpServers").path("weather").path("enabled").asBoolean(false));

        assertFalse(store.setEnabled("ghost", McpConfigStore.Target.USER, false), "不存在的条目不写入");
        assertTrue(store.contains("weather", McpConfigStore.Target.USER));
        assertFalse(store.contains("weather", McpConfigStore.Target.PROJECT));
    }

    @Test
    void 禁用条目仍被加载器列出但标记为禁用() throws Exception {
        McpConfigStore store = store();
        Path userFile = store.configPath(McpConfigStore.Target.USER);
        Files.createDirectories(userFile.getParent());
        Files.writeString(userFile, """
                {"mcpServers": {"weather": {"url": "http://weather/mcp", "enabled": false}}}
                """);

        var defs = new McpServerLoader(new ObjectMapper(),
                new org.springframework.mock.env.MockEnvironment(), userFile, tempDir.resolve("none.json")).load();
        assertFalse(defs.get("weather").enabled());
    }

    @Test
    void 删除只移除目标文件中的条目() throws Exception {
        McpConfigStore store = store();
        Path userFile = store.configPath(McpConfigStore.Target.USER);
        Path projectFile = store.configPath(McpConfigStore.Target.PROJECT);
        Files.createDirectories(userFile.getParent());
        Files.createDirectories(projectFile.getParent());
        Files.writeString(userFile, """
                {"mcpServers": {"a": {"url": "http://a/mcp"}, "b": {"url": "http://b/mcp"}}}
                """);
        Files.writeString(projectFile, """
                {"mcpServers": {"a": {"url": "http://project-a/mcp"}}}
                """);

        assertFalse(store.deleteServer("ghost", McpConfigStore.Target.USER));
        assertTrue(store.deleteServer("a", McpConfigStore.Target.USER));

        com.fasterxml.jackson.databind.JsonNode user = new ObjectMapper().readTree(userFile.toFile());
        assertFalse(user.path("mcpServers").has("a"));
        assertTrue(user.path("mcpServers").has("b"));
        com.fasterxml.jackson.databind.JsonNode project = new ObjectMapper().readTree(projectFile.toFile());
        assertTrue(project.path("mcpServers").has("a"), "项目级同名条目不受影响");
    }

    @Test
    void 配置文件损坏时拒绝写入_不抹掉原内容() throws Exception {
        McpConfigStore store = store();
        Path userFile = store.configPath(McpConfigStore.Target.USER);
        Files.createDirectories(userFile.getParent());
        String raw = "[\"not-an-object\"]";
        Files.writeString(userFile, raw);

        assertThrows(IllegalStateException.class, () -> store.importServers(
                "{\"mcpServers\":{\"a\":{\"url\":\"http://localhost:1/mcp\"}}}",
                McpConfigStore.Target.USER, true));
        assertEquals(raw, Files.readString(userFile), "拒绝写入时原文件不能动");

        Files.writeString(userFile, "{\"mcpServers\":{},");   // 多一个逗号：语法错误同样拒绝
        assertThrows(IllegalStateException.class, () -> store.importServers(
                "{\"mcpServers\":{\"a\":{\"url\":\"http://localhost:1/mcp\"}}}",
                McpConfigStore.Target.USER, true));
        assertEquals("{\"mcpServers\":{},", Files.readString(userFile));
    }
}
