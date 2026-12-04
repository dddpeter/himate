package top.dddpeter.himate.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * MCP 客户端与工具提供方配置（原生 langchain4j-mcp，仅 HTTP 传输）。
 *
 * <p>服务器来源（合并加载，同名时先加载者被后者覆盖）：
 * <ol>
 *   <li>用户级 {@code ~/.himate/mcp.json}</li>
 *   <li>项目级 {@code ./.himate/mcp.json}</li>
 *   <li>旧版 application.yml {@code mcp.servers.<name>.*}（search/database）</li>
 * </ol>
 *
 * <p>mcp.json 格式（对齐 Claude Desktop，仅支持 http 类型条目）：
 * <pre>{@code
 * {
 *   "mcpServers": {
 *     "weather": {
 *       "url": "http://localhost:3002/mcp",
 *       "enabled": true,
 *       "timeout": 60,
 *       "headers": {"Authorization": "Bearer xxx"}
 *     }
 *   }
 * }
 * }</pre>
 *
 * <p>多个 MCP Server 由 {@link McpToolProvider} 统一聚合，单个 server 不可用时其余仍可用。
 */
@Configuration
public class McpConfig {

    private static final Logger log = LoggerFactory.getLogger(McpConfig.class);

    /** mcp.json 相对路径（用户级相对家目录，项目级相对工作目录）。 */
    private static final String CONFIG_RELATIVE_PATH = ".himate/mcp.json";

    /** 单个 HTTP MCP server 的配置定义。 */
    record ServerDef(String name, String url, boolean enabled, Duration timeout, Map<String, String> headers) {
    }

    /** 项目级 mcp.json：优先工作目录，从子目录（如 backend/）启动时向上探一层到仓库根。 */
    private static Path projectConfigPath() {
        Path cwd = Path.of(System.getProperty("user.dir"));
        if (Files.isRegularFile(cwd.resolve(CONFIG_RELATIVE_PATH))) {
            return cwd.resolve(CONFIG_RELATIVE_PATH);
        }
        Path parent = cwd.resolve("..").resolve(CONFIG_RELATIVE_PATH).normalize();
        return Files.isRegularFile(parent) ? parent : cwd.resolve(CONFIG_RELATIVE_PATH);
    }

    @Bean(destroyMethod = "close")
    public McpClients mcpClients(Environment env, ObjectMapper objectMapper) {
        LinkedHashMap<String, ServerDef> defs = new LinkedHashMap<>();
        // 用户级在前、项目级在后 → 同名条目项目级覆盖用户级
        loadJsonConfig(objectMapper, Path.of(System.getProperty("user.home"), CONFIG_RELATIVE_PATH), defs);
        loadJsonConfig(objectMapper, projectConfigPath(), defs);
        loadLegacyYml(env, defs);

        List<McpClient> clients = new ArrayList<>();
        for (ServerDef def : defs.values()) {
            if (!def.enabled()) {
                log.info("MCP server [{}] 已禁用，跳过", def.name());
                continue;
            }
            try {
                clients.add(buildClient(def));
                log.info("MCP server [{}] 已加载 → {} (timeout={}s, headers={})",
                        def.name(), def.url(), def.timeout().toSeconds(), def.headers().keySet());
            } catch (Exception e) {
                log.warn("MCP server [{}] 初始化失败，跳过: {}", def.name(), e.getMessage());
            }
        }
        return new McpClients(clients);
    }

    /**
     * 聚合所有已启用的 McpClient 为一个工具提供方。
     * <p>failIfOneServerFails=false：单个 server 故障不影响其余工具暴露。
     */
    @Bean
    public McpToolProvider mcpToolProvider(McpClients mcpClients) {
        List<McpClient> active = mcpClients.list().stream().filter(Objects::nonNull).toList();
        log.info("McpToolProvider active clients: {}", active.size());
        return McpToolProvider.builder()
                .mcpClients(active)
                .failIfOneServerFails(false)
                .build();
    }

    private void loadJsonConfig(ObjectMapper objectMapper, Path file, LinkedHashMap<String, ServerDef> defs) {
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
                        node.path("enabled").asBoolean(true), Duration.ofSeconds(timeoutSec), headers));
            }
            log.info("已读取 MCP 配置 {}: {} 个 server", file, servers.size());
        } catch (IOException e) {
            log.warn("MCP 配置文件读取失败 {}: {}", file, e.getMessage());
        }
    }

    /** 兼容旧 application.yml 的 mcp.servers.search / mcp.servers.database 配置。 */
    private void loadLegacyYml(Environment env, LinkedHashMap<String, ServerDef> defs) {
        for (String name : List.of("search", "database")) {
            String url = env.getProperty("mcp.servers." + name + ".url");
            if (url == null || url.isBlank()) {
                continue;
            }
            boolean enabled = env.getProperty("mcp.servers." + name + ".enabled", Boolean.class, false);
            long timeoutSec = env.getProperty("mcp.servers." + name + ".timeout", Long.class, 60L);
            // mcp.json 中同名条目优先，不覆盖
            defs.putIfAbsent(name, new ServerDef(name, url.trim(), enabled, Duration.ofSeconds(timeoutSec), Map.of()));
        }
    }

    private McpClient buildClient(ServerDef def) {
        var transportBuilder = StreamableHttpMcpTransport.builder()
                .url(def.url())
                .timeout(def.timeout());
        if (!def.headers().isEmpty()) {
            transportBuilder.customHeaders(def.headers());
        }
        return DefaultMcpClient.builder()
                .key(def.name())
                .protocolVersion("2025-11-25")
                .transport(transportBuilder.build())
                .toolExecutionTimeout(def.timeout())
                .build();
    }
}
