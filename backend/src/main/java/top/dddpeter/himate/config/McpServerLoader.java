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
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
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
 * <p>mcp.json 支持三类条目（{@code type} 字段显式声明；带 command 的条目自动按 stdio 识别，
 * 兼容 Claude Desktop 风格片段）：
 * <ul>
 *   <li>{@code http}（缺省）：streamable-http 远程 server，{@code {"url":...,"headers":{...}}}</li>
 *   <li>{@code sse}：旧版 SSE 远程 server，{@code {"type":"sse","url":...}}</li>
 *   <li>{@code stdio}：本地子进程 server，{@code {"type":"stdio","command":"npx","args":[...],
 *       "env":{...},"envInherit":true}}；command 也接受完整数组形式；
 *       envInherit=false 时子进程只带极简基础环境 + env（封闭模式）</li>
 * </ul>
 */
public class McpServerLoader {

    private static final Logger log = LoggerFactory.getLogger(McpServerLoader.class);

    /** mcp.json 相对路径（用户级相对家目录，项目级相对工作目录）。 */
    static final String CONFIG_RELATIVE_PATH = ".himate/mcp.json";

    public static final String TYPE_HTTP = "http";
    public static final String TYPE_SSE = "sse";
    public static final String TYPE_STDIO = "stdio";

    /**
     * 单个 MCP server 的配置定义。
     *
     * @param type  http / sse / stdio
     * @param url   远程目标（stdio 为空）
     * @param command stdio 完整命令行（程序 + 参数；远程类型为空）
     * @param env   stdio 环境变量覆盖（远程类型为空）
     * @param envInherit stdio 子进程是否继承完整用户环境（false=封闭模式，仅基础环境 + env）
     * @param source 定义来源（配置文件路径；旧版 yml 为 "application.yml"），管理界面据此定位删除目标
     * @param protocolVersion 可选的 MCP 协议版本（如 2024-11-05）；为 null 时用 SDK 默认值
     */
    public record ServerDef(String name, String type, String url, boolean enabled, Duration timeout,
                            Map<String, String> headers, List<String> command, Map<String, String> env,
                            boolean envInherit, String source, String protocolVersion) {

        public static final String TYPE_HTTP = McpServerLoader.TYPE_HTTP;
        public static final String TYPE_SSE = McpServerLoader.TYPE_SSE;
        public static final String TYPE_STDIO = McpServerLoader.TYPE_STDIO;

        /** 是否 stdio 本地进程型 server。 */
        public boolean stdio() {
            return TYPE_STDIO.equals(type);
        }

        /** 界面/日志展示用目标：stdio 显示完整命令行，远程显示 url。 */
        public String target() {
            return stdio() ? String.join(" ", command) : url;
        }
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
                String rawType = node.path("type").asText("").trim().toLowerCase(Locale.ROOT);
                String type = normalizeType(rawType);
                boolean hasCommand = node.has("command");
                ServerDef def;
                if (TYPE_STDIO.equals(type) || (type == null && hasCommand)) {
                    def = parseStdio(name, node, file);
                } else if (type != null && hasCommand) {
                    log.warn("MCP server [{}] type={} 与 command 字段冲突，跳过（来源 {}）", name, rawType, file);
                    continue;
                } else if (type == null && !rawType.isEmpty()) {
                    log.warn("MCP server [{}] 不支持的 type={}（支持 http/sse/stdio），跳过（来源 {}）",
                            name, rawType, file);
                    continue;
                } else {
                    def = parseRemote(name, node, type, file);
                }
                if (def != null) {
                    defs.put(name, def);
                }
            }
            log.info("已读取 MCP 配置 {}: {} 个 server", file, servers.size());
        } catch (IOException e) {
            log.warn("MCP 配置文件读取失败 {}: {}", file, e.getMessage());
        }
    }

    /** 远程 server（http/sse）解析：缺 url 跳过。 */
    private ServerDef parseRemote(String name, JsonNode node, String type, Path file) {
        JsonNode url = node.get("url");
        if (url == null || url.asText().isBlank()) {
            log.warn("MCP server [{}] 缺少 url，跳过（来源 {}）", name, file);
            return null;
        }
        int timeoutSec = node.path("timeout").asInt(60);
        Map<String, String> headers = new LinkedHashMap<>();
        JsonNode headersNode = node.get("headers");
        if (headersNode != null && headersNode.isObject()) {
            headersNode.fields().forEachRemaining(h -> headers.put(h.getKey(), h.getValue().asText()));
        }
        String protocolVersion = node.path("protocolVersion").asText("").trim();
        return new ServerDef(name, type == null ? TYPE_HTTP : type, url.asText().trim(),
                node.path("enabled").asBoolean(true), Duration.ofSeconds(timeoutSec), headers,
                List.of(), Map.of(), true, file.toString(),
                protocolVersion.isEmpty() ? null : protocolVersion);
    }

    /** stdio server 解析：command 必须有效，否则跳过。 */
    private ServerDef parseStdio(String name, JsonNode node, Path file) {
        List<String> command = parseCommand(node);
        if (command.isEmpty()) {
            log.warn("MCP server [{}] 为 stdio 类型但缺少有效 command，跳过（来源 {}）", name, file);
            return null;
        }
        int timeoutSec = node.path("timeout").asInt(60);
        return new ServerDef(name, TYPE_STDIO, "", node.path("enabled").asBoolean(true),
                Duration.ofSeconds(timeoutSec), Map.of(), List.copyOf(command),
                parseEnv(node), node.path("envInherit").asBoolean(true), file.toString(), null);
    }

    /** 规范化 type 字段：http/sse/stdio（streamable-http 视为 http 别名）；未知或空返回 null。 */
    static String normalizeType(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        return switch (v) {
            case "http", "streamable-http" -> TYPE_HTTP;
            case "sse" -> TYPE_SSE;
            case "stdio" -> TYPE_STDIO;
            default -> null;
        };
    }

    /** 解析 stdio 命令为完整命令行：command 为字符串（配 args 数组）或直接给完整数组。 */
    static List<String> parseCommand(JsonNode node) {
        List<String> out = new ArrayList<>();
        JsonNode command = node.get("command");
        if (command != null && command.isTextual() && !command.asText().isBlank()) {
            out.add(command.asText().trim());
        } else if (command != null && command.isArray()) {
            command.forEach(c -> {
                if (c.isTextual() && !c.asText().isBlank()) {
                    out.add(c.asText().trim());
                }
            });
        }
        JsonNode args = node.get("args");
        if (args != null && args.isArray()) {
            args.forEach(a -> {
                if (a.isTextual() && !a.asText().isBlank()) {
                    out.add(a.asText().trim());
                }
            });
        }
        return out;
    }

    /** 解析 stdio env 字段（字符串 map）。 */
    static Map<String, String> parseEnv(JsonNode node) {
        Map<String, String> out = new LinkedHashMap<>();
        JsonNode env = node.get("env");
        if (env != null && env.isObject()) {
            env.fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().asText()));
        }
        return out;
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
            defs.putIfAbsent(name, new ServerDef(name, TYPE_HTTP, url.trim(), enabled,
                    Duration.ofSeconds(timeoutSec), Map.of(), List.of(), Map.of(), true,
                    "application.yml", null));
        }
    }
}
