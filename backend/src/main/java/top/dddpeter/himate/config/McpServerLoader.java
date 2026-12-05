package top.dddpeter.himate.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP server 配置加载器（PLAN-V3 R3）：把「配置文件 → server 定义」的逻辑从 Spring 装配中抽出，
 * 便于热加载时反复调用，也便于单测（直接给定路径与环境）。
 *
 * <p>合并顺序（同名时后者覆盖前者）：
 * <ol>
 *   <li>用户级 {@code ~/.himate/mcp.json}</li>
 *   <li>项目级 {@code ./.himate/mcp.json}（从子目录启动时向上探一层）</li>
 *   <li>旧版 application.yml {@code mcp.servers.<name>.*}（仅补缺，不覆盖 json）</li>
 * </ol>
 *
 * <p>mcp.json 仅支持 http 类型条目：{@code {"mcpServers":{"name":{"url":"...","enabled":true,"timeout":60,"headers":{...}}}}}
 */
public class McpServerLoader {

    private static final Logger log = LoggerFactory.getLogger(McpServerLoader.class);

    /** mcp.json 相对路径（用户级相对家目录，项目级相对工作目录）。 */
    static final String CONFIG_RELATIVE_PATH = ".himate/mcp.json";

    /**
     * 单个 HTTP MCP server 的配置定义。
     *
     * @param source 定义来源（配置文件路径；旧版 yml 为 "application.yml"），管理界面据此定位删除目标
     */
    public record ServerDef(String name, String url, boolean enabled, Duration timeout,
                            Map<String, String> headers, String source) {
    }

    private final ObjectMapper objectMapper;
    private final Environment env;
    private final Path userConfigPath;
    private final Path projectConfigPath;

    public McpServerLoader(ObjectMapper objectMapper, Environment env) {
        this(objectMapper, env,
                Path.of(System.getProperty("user.home"), CONFIG_RELATIVE_PATH),
                resolveProjectConfigPath());
    }

    /** 测试用：显式指定配置文件路径。 */
    McpServerLoader(ObjectMapper objectMapper, Environment env, Path userConfigPath, Path projectConfigPath) {
        this.objectMapper = objectMapper;
        this.env = env;
        this.userConfigPath = userConfigPath;
        this.projectConfigPath = projectConfigPath;
    }

    /** 项目级 mcp.json：优先工作目录，从子目录（如 backend/）启动时向上探一层到仓库根。 */
    static Path resolveProjectConfigPath() {
        Path cwd = Path.of(System.getProperty("user.dir"));
        if (Files.isRegularFile(cwd.resolve(CONFIG_RELATIVE_PATH))) {
            return cwd.resolve(CONFIG_RELATIVE_PATH);
        }
        Path parent = cwd.resolve("..").resolve(CONFIG_RELATIVE_PATH).normalize();
        return Files.isRegularFile(parent) ? parent : cwd.resolve(CONFIG_RELATIVE_PATH);
    }

    /** 加载合并后的 server 定义（按出现顺序）。 */
    public LinkedHashMap<String, ServerDef> load() {
        LinkedHashMap<String, ServerDef> defs = new LinkedHashMap<>();
        // 用户级在前、项目级在后 → 同名条目项目级覆盖用户级
        loadJsonConfig(userConfigPath, defs);
        loadJsonConfig(projectConfigPath, defs);
        loadLegacyYml(defs);
        return defs;
    }

    public Path userConfigPath() {
        return userConfigPath;
    }

    /** 用户级 mcp.json 路径（不依赖实例，供导入/删除写配置时复用）。 */
    public static Path defaultUserConfigPath() {
        return Path.of(System.getProperty("user.home"), CONFIG_RELATIVE_PATH);
    }

    public Path projectConfigPath() {
        return projectConfigPath;
    }

    private void loadJsonConfig(Path file, LinkedHashMap<String, ServerDef> defs) {
        if (!Files.isRegularFile(file)) {
            log.info("MCP 配置文件不存在，跳过: {}", file);
            return;
        }
        try {
            JsonNode root = objectMapper.readTree(file.toFile());
            JsonNode servers = root.get("mcpServers");
            if (servers == null || !servers.isObject()) {
                log.warn("MCP 配置文件缺少 mcpServers 对象，跳过: {}", file);
                return;
            }
            Iterator<Map.Entry<String, JsonNode>> it = servers.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> entry = it.next();
                String name = entry.getKey();
                JsonNode node = entry.getValue();
                JsonNode url = node.get("url");
                if (url == null || url.asText().isBlank()) {
                    log.warn("MCP server [{}] 缺少 url（仅支持 http 类型），跳过（来源 {}）", name, file);
                    continue;
                }
                int timeoutSec = node.path("timeout").asInt(60);
                Map<String, String> headers = new LinkedHashMap<>();
                JsonNode headersNode = node.get("headers");
                if (headersNode != null && headersNode.isObject()) {
                    headersNode.fields().forEachRemaining(h -> headers.put(h.getKey(), h.getValue().asText()));
                }
                defs.put(name, new ServerDef(name, url.asText().trim(),
                        node.path("enabled").asBoolean(true), Duration.ofSeconds(timeoutSec), headers,
                        file.toString()));
            }
            log.info("已读取 MCP 配置 {}: {} 个 server", file, servers.size());
        } catch (IOException e) {
            log.warn("MCP 配置文件读取失败 {}: {}", file, e.getMessage());
        }
    }

    /** 兼容旧 application.yml 的 mcp.servers.search / mcp.servers.database 配置。 */
    private void loadLegacyYml(LinkedHashMap<String, ServerDef> defs) {
        for (String name : List.of("search", "database")) {
            String url = env.getProperty("mcp.servers." + name + ".url");
            if (url == null || url.isBlank()) {
                continue;
            }
            boolean enabled = env.getProperty("mcp.servers." + name + ".enabled", Boolean.class, false);
            long timeoutSec = env.getProperty("mcp.servers." + name + ".timeout", Long.class, 60L);
            // mcp.json 中同名条目优先，不覆盖
            defs.putIfAbsent(name, new ServerDef(name, url.trim(), enabled, Duration.ofSeconds(timeoutSec),
                    Map.of(), "application.yml"));
        }
    }
}