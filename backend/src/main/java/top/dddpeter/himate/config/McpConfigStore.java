package top.dddpeter.himate.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * mcp.json 的可写配置层（粘贴批量导入 / 删除 server）。
 *
 * <p>{@link McpServerLoader} 只读；本类负责把外部粘贴的 Claude Desktop 风格片段
 * （{@code {"mcpServers":{...}}}、裸 name→server 映射、单个 server 对象）解析成规范条目，
 * 再合并写回用户级 {@code ~/.himate/mcp.json} 或项目级 {@code .himate/mcp.json}。
 * 写入走同目录临时文件 + 原子替换，保留原文件中的其他字段。
 *
 * <p>支持 http / sse / stdio 三类条目（{@code type} 字段声明；带 command 的条目自动按 stdio
 * 识别，兼容 Claude Desktop 风格片段）。stdio 写回规范化为
 * {@code {"type":"stdio","command":...,"args":[...],"env":{...}}}；http/sse 条目剔除误入的
 * stdio 字段并补显式 {@code type}。
 */
@Component
public class McpConfigStore {

    private static final Logger log = LoggerFactory.getLogger(McpConfigStore.class);

    /** server 名允许的字符（文件/日志/客户端 key 复用，避免空白与特殊字符）。 */
    private static final Pattern NAME_PATTERN = Pattern.compile("[A-Za-z0-9._\\-]{1,64}");
    private static final Pattern HTTP_URL_PATTERN = Pattern.compile("(?i)^https?://\\S+$");
    /** stdio 专属字段：导入时剔除，避免被误当成 http 条目。 */
    private static final List<String> STDIO_FIELDS = List.of("command", "args", "env");

    /** 配置写入目标。 */
    public enum Target {
        USER, PROJECT;

        public static Target parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return USER;
            }
            String v = raw.trim().toLowerCase();
            return switch (v) {
                case "user" -> USER;
                case "project" -> PROJECT;
                default -> throw new IllegalArgumentException("target 只能是 user 或 project：" + raw);
            };
        }
    }

    /** 解析出的单个条目（config 为写回 mcp.json 的规范节点；skipReason 非空表示不支持）。 */
    public record Parsed(String name, String type, String url, ObjectNode config, String skipReason) {
    }

    /** 导入预览/结果中的单条动作。action: add / replace / skip。 */
    public record Entry(String name, String type, String url, String action, String reason) {
    }

    /** 导入预览或执行结果。 */
    public record Result(String target, String configPath, List<Entry> entries, List<String> warnings) {
        public long addCount() {
            return entries.stream().filter(e -> "add".equals(e.action())).count();
        }

        public long replaceCount() {
            return entries.stream().filter(e -> "replace".equals(e.action())).count();
        }

        public long skipCount() {
            return entries.stream().filter(e -> "skip".equals(e.action())).count();
        }
    }

    private final ObjectMapper mapper;
    private final Path userConfigPath;
    private final Path projectConfigPath;

    @Autowired
    public McpConfigStore(ObjectMapper mapper) {
        this(mapper,
                McpServerLoader.defaultUserConfigPath(),
                McpServerLoader.resolveProjectConfigPath());
    }

    /** 测试用：显式指定用户级/项目级 mcp.json 路径。 */
    McpConfigStore(ObjectMapper mapper, Path userConfigPath, Path projectConfigPath) {
        this.mapper = mapper;
        this.userConfigPath = userConfigPath;
        this.projectConfigPath = projectConfigPath;
    }

    public Path configPath(Target target) {
        return target == Target.USER ? userConfigPath : projectConfigPath;
    }

    /**
     * 解析粘贴文本，只做语法解析与条目校验，不读写配置文件。
     *
     * @throws IllegalArgumentException JSON 无法解析或未发现任何 server 条目
     */
    public List<Parsed> parse(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("粘贴内容为空");
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            throw new IllegalArgumentException("未找到 JSON 对象，请粘贴包含 mcpServers 的完整片段");
        }
        JsonNode root;
        try {
            root = mapper.readTree(text.substring(start, end + 1));
        } catch (Exception e) {
            throw new IllegalArgumentException("JSON 解析失败：" + e.getMessage());
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("JSON 顶层必须是对象");
        }

        Map<String, JsonNode> rawEntries = new LinkedHashMap<>();
        JsonNode servers = root.get("mcpServers");
        if (servers == null || !servers.isObject()) {
            servers = root.get("servers");
        }
        if (servers != null && servers.isObject()) {
            servers.fields().forEachRemaining(e -> rawEntries.put(e.getKey(), e.getValue()));
        } else if (root.has("url") || root.has("command") || root.has("serverUrl")) {
            String name = root.path("name").asText("").trim();
            rawEntries.put(name.isEmpty() ? "mcp-server" : name, root);
        } else {
            // 裸映射：{"weather": {...}, "search": {...}}
            Iterator<Map.Entry<String, JsonNode>> it = root.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                if (e.getValue().isObject() || e.getValue().isTextual()) {
                    rawEntries.put(e.getKey(), e.getValue());
                }
            }
        }
        if (rawEntries.isEmpty()) {
            throw new IllegalArgumentException("未发现 server 条目（支持 mcpServers / servers / 裸映射）");
        }

        List<Parsed> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Map.Entry<String, JsonNode> e : rawEntries.entrySet()) {
            String name = e.getKey() == null ? "" : e.getKey().trim();
            JsonNode node = e.getValue();
            if (!seen.add(name)) {
                out.add(new Parsed(name, "", "", null, "同一段内容里名称重复，仅保留最后一条"));
                continue;
            }
            if (!NAME_PATTERN.matcher(name).matches()) {
                out.add(new Parsed(name, "", "", null, "名称只能包含字母/数字/._-（≤64 字符）"));
                continue;
            }
            String rawType = node == null ? "" : node.path("type").asText("").trim().toLowerCase(Locale.ROOT);
            String type = McpServerLoader.normalizeType(rawType);
            boolean hasCommand = node != null && node.has("command");
            String url = extractUrl(node);

            // stdio：显式 type=stdio，或未声明 type 但带 command（Claude Desktop 风格）
            if (McpServerLoader.TYPE_STDIO.equals(type) || (type == null && hasCommand)) {
                List<String> command = McpServerLoader.parseCommand(node);
                if (command.isEmpty()) {
                    out.add(new Parsed(name, McpServerLoader.TYPE_STDIO, "", null,
                            "stdio 条目缺少有效 command"));
                    continue;
                }
                ObjectNode config = mapper.createObjectNode();
                config.put("type", McpServerLoader.TYPE_STDIO);
                config.put("command", command.get(0));
                if (command.size() > 1) {
                    ArrayNode argsNode = config.putArray("args");
                    command.subList(1, command.size()).forEach(argsNode::add);
                }
                Map<String, String> env = McpServerLoader.parseEnv(node);
                if (!env.isEmpty()) {
                    ObjectNode envNode = config.putObject("env");
                    env.forEach(envNode::put);
                }
                config.put("enabled", node.path("enabled").asBoolean(true));
                if (node.has("timeout")) {
                    config.put("timeout", node.path("timeout").asInt(60));
                }
                if (!node.path("envInherit").asBoolean(true)) {
                    config.put("envInherit", false);
                }
                out.add(new Parsed(name, McpServerLoader.TYPE_STDIO, "", config, null));
                continue;
            }
            if (type != null && hasCommand) {
                out.add(new Parsed(name, type, url, null, "type=" + rawType + " 与 command 字段冲突"));
                continue;
            }
            if (type == null && !rawType.isEmpty()) {
                out.add(new Parsed(name, "", url, null,
                        "不支持的 type=" + rawType + "（支持 http/sse/stdio）"));
                continue;
            }
            if (url.isEmpty()) {
                out.add(new Parsed(name, "", "", null, "缺少 url 或 command 字段"));
                continue;
            }
            String resolvedType = type == null ? McpServerLoader.TYPE_HTTP : type;
            if (!HTTP_URL_PATTERN.matcher(url).matches()) {
                out.add(new Parsed(name, resolvedType, url, null, "仅支持 http(s) URL"));
                continue;
            }
            ObjectNode config;
            if (node != null && node.isObject()) {
                config = ((ObjectNode) node).deepCopy();
                STDIO_FIELDS.forEach(config::remove);
            } else {
                config = mapper.createObjectNode();
            }
            config.put("url", url);
            config.put("type", resolvedType);
            out.add(new Parsed(name, resolvedType, url, config, null));
        }
        return out;
    }

    /** 预览：解析 + 计算 add/replace/skip（不写入）。 */
    public Result preview(String raw, Target target, boolean overwrite) {
        List<Parsed> parsed = parse(raw);
        return plan(parsed, target, readServers(target), overwrite);
    }

    /**
     * 执行导入：冲突条目在 overwrite=false 时跳过；写入后由调用方触发 {@code McpManager.reload()}。
     *
     * @throws IllegalArgumentException 解析失败
     */
    public Result importServers(String raw, Target target, boolean overwrite) {
        List<Parsed> parsed = parse(raw);
        ObjectNode fileRoot = readFileRoot(target);
        ObjectNode servers = serversNode(fileRoot);
        Result planned = plan(parsed, target, servers, overwrite);
        for (Entry entry : planned.entries()) {
            if (!"add".equals(entry.action()) && !"replace".equals(entry.action())) {
                continue;
            }
            Parsed source = parsed.stream()
                    .filter(p -> p.name().equals(entry.name()) && p.config() != null)
                    .findFirst().orElse(null);
            if (source != null) {
                servers.set(entry.name(), source.config());
            }
        }
        writeFileRoot(target, fileRoot);
        log.info("MCP 导入完成（{}）：新增 {} 条，替换 {} 条，跳过 {} 条 → {}",
                target, planned.addCount(), planned.replaceCount(), planned.skipCount(), configPath(target));
        return planned;
    }

    /**
     * 从指定目标文件删除 server。
     *
     * @return 是否确实删除了条目
     */
    public boolean deleteServer(String name, Target target) {
        if (name == null || name.isBlank()) {
            return false;
        }
        ObjectNode fileRoot = readFileRoot(target);
        ObjectNode servers = serversNode(fileRoot);
        if (servers.remove(name) == null) {
            return false;
        }
        writeFileRoot(target, fileRoot);
        log.info("MCP server [{}] 已从 {} 删除", name, configPath(target));
        return true;
    }

    /**
     * 设置指定层级配置里 server 的 enabled 标记（重启/重载后生效）。
     *
     * @return 目标文件里是否存在该 server（application.yml 或另一层级不算）
     */
    public boolean setEnabled(String name, Target target, boolean enabled) {
        if (name == null || name.isBlank()) {
            return false;
        }
        ObjectNode fileRoot = readFileRoot(target);
        ObjectNode servers = serversNode(fileRoot);
        JsonNode node = servers.get(name);
        if (node == null || !node.isObject()) {
            return false;
        }
        ((ObjectNode) node).put("enabled", enabled);
        writeFileRoot(target, fileRoot);
        log.info("MCP server [{}] 在 {} 中已{}（目标文件已有条目）", name, configPath(target),
                enabled ? "启用" : "禁用");
        return true;
    }

    /** 指定层级的配置里是否有该 server（用于提示同名覆盖）。 */
    public boolean contains(String name, Target target) {
        if (name == null || name.isBlank()) {
            return false;
        }
        return serversNode(readFileRoot(target)).has(name);
    }

    /**
     * 读取指定层级配置里 server 的原始 JSON 定义（供管理界面「编辑」预填）。
     *
     * @return 该条目的完整配置节点；目标文件里不存在或不是对象时返回 null
     */
    public JsonNode readServer(String name, Target target) {
        if (name == null || name.isBlank()) {
            return null;
        }
        JsonNode node = serversNode(readFileRoot(target)).get(name);
        return node != null && node.isObject() ? node.deepCopy() : null;
    }

    // ==================== 内部 ====================

    private static String extractUrl(JsonNode node) {
        if (node == null) {
            return "";
        }
        if (node.isTextual()) {
            return node.asText().trim();
        }
        JsonNode url = node.get("url");
        if (url == null || url.asText().isBlank()) {
            url = node.get("serverUrl");
        }
        return url == null ? "" : url.asText().trim();
    }

    private Result plan(List<Parsed> parsed, Target target, ObjectNode existing, boolean overwrite) {
        List<Entry> entries = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Set<String> names = new LinkedHashSet<>();
        for (Parsed p : parsed) {
            if (p.skipReason() != null) {
                entries.add(new Entry(p.name(), p.type(), p.url(), "skip", p.skipReason()));
                continue;
            }
            if (!names.add(p.name())) {
                entries.add(new Entry(p.name(), p.type(), p.url(), "skip", "同一段内容里名称重复，仅保留第一条"));
                continue;
            }
            boolean exists = existing.has(p.name());
            if (!exists) {
                entries.add(new Entry(p.name(), p.type(), p.url(), "add", "新增"));
            } else if (overwrite) {
                entries.add(new Entry(p.name(), p.type(), p.url(), "replace", "同名 server 已存在，将覆盖"));
            } else {
                entries.add(new Entry(p.name(), p.type(), p.url(), "skip", "同名 server 已存在，未勾选覆盖"));
            }
        }
        // 项目级同名会覆盖用户级：导入用户级时提醒，避免「导入成功但看不到新的」
        if (target == Target.USER) {
            Set<String> projectNames = fieldNames(readServers(Target.PROJECT));
            for (Entry e : entries) {
                if (!"skip".equals(e.action()) && projectNames.contains(e.name())) {
                    warnings.add("项目级配置已有同名 server「" + e.name() + "」，项目级优先，导入的用户级条目不会生效");
                }
            }
        }
        return new Result(target.name().toLowerCase(), configPath(target).toString(), entries, warnings);
    }

    private static Set<String> fieldNames(ObjectNode node) {
        Set<String> out = new LinkedHashSet<>();
        node.fieldNames().forEachRemaining(out::add);
        return out;
    }

    /** 读取整个配置文件；不存在时返回空对象，不建文件。内容不是 JSON 对象时拒绝，不替用户"重建"。 */
    private ObjectNode readServers(Target target) {
        return serversNode(readFileRoot(target)).deepCopy();
    }

    private ObjectNode readFileRoot(Target target) {
        Path file = configPath(target);
        if (!Files.isRegularFile(file)) {
            return mapper.createObjectNode();
        }
        try {
            JsonNode node = mapper.readTree(Files.readAllBytes(file));
            if (node != null && node.isObject()) {
                return (ObjectNode) node;
            }
            // 语法错误走下面的 catch；能解析但顶层不是对象（数组/字符串）同样不能当空文件接着写，
            // 否则下一次写入就把原内容整个抹掉
            throw new IllegalStateException("MCP 配置文件顶层不是 JSON 对象，已中止（未修改原文件）：" + file);
        } catch (IOException e) {
            throw new IllegalStateException("读取 MCP 配置失败 " + file + "：" + e.getMessage(), e);
        }
    }

    private ObjectNode serversNode(ObjectNode fileRoot) {
        JsonNode servers = fileRoot.get("mcpServers");
        if (servers != null && servers.isObject()) {
            return (ObjectNode) servers;
        }
        ObjectNode created = mapper.createObjectNode();
        fileRoot.set("mcpServers", created);
        return created;
    }

    /** 写回 mcp.json：同目录临时文件 + 原子替换，保留其他顶层字段。 */
    private void writeFileRoot(Target target, ObjectNode fileRoot) {
        Path file = configPath(target).toAbsolutePath();
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            String json = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(fileRoot);
            Path tmp = Files.createTempFile(parent, ".mcp-", ".json.tmp");
            try {
                Files.writeString(tmp, json + System.lineSeparator(), StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicFailed) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new IllegalStateException("写入 MCP 配置失败 " + file + "：" + e.getMessage(), e);
        }
    }
}
