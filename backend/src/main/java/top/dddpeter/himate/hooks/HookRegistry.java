package top.dddpeter.himate.hooks;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * hook 配置注册表（PLAN-HOOKS）：读 {@code ~/.himate/hooks.json}（用户级）与
 * {@code .himate/hooks.json}（项目级，从子目录启动向上探一层），合并成
 * 「事件 → 匹配条目列表」快照；{@link #reload()} 原子替换快照（热重载）。
 *
 * <p>配置形态兼容 Claude Code：{@code {"PreToolUse":[{"matcher":"Bash","hooks":[
 * {"type":"command","command":"...","timeout":60}]}]}}——两级结构（事件 → matcher 组 → hooks）。
 * 同名事件两级叠加执行（用户级在前、项目级在后）；事件名大小写不敏感（归一为官方驼峰名）。
 *
 * <p>故障面全降级（dsh 口径）：文件缺失/损坏/结构不对 → 注册 0 hook + WARN，agent 照常启动；
 * 单条目解析失败跳过该条不拖垮整个文件。只支持 {@code type:"command"} 形态，其余告警跳过。
 */
@Component
public class HookRegistry {

    private static final Logger log = LoggerFactory.getLogger(HookRegistry.class);

    /** hooks.json 相对路径（用户级相对家目录，项目级相对工作目录），与 mcp.json 同款布局。 */
    static final String CONFIG_RELATIVE_PATH = ".himate/hooks.json";

    private final ObjectMapper objectMapper;
    private final Path userConfigPath;
    private final Path projectConfigPath;

    /** 不可变快照：官方事件名 → 匹配条目。reload 原子替换。 */
    private volatile Map<String, List<HookProtocol.MatcherGroup>> snapshot = Map.of();
    private volatile Instant loadedAt;
    private volatile String lastError;

    @Autowired
    public HookRegistry(ObjectMapper objectMapper) {
        this(objectMapper,
                Path.of(System.getProperty("user.home"), CONFIG_RELATIVE_PATH),
                resolveProjectConfigPath());
        reload();
    }

    /** 测试用：显式指定配置文件路径（不自动 reload）。 */
    HookRegistry(ObjectMapper objectMapper, Path userConfigPath, Path projectConfigPath) {
        this.objectMapper = objectMapper;
        this.userConfigPath = userConfigPath;
        this.projectConfigPath = projectConfigPath;
    }

    /** 项目级 hooks.json：优先工作目录，从子目录（如 backend/）启动时向上探一层（McpServerLoader 同款）。 */
    static Path resolveProjectConfigPath() {
        Path cwd = Path.of(System.getProperty("user.dir"));
        if (Files.isRegularFile(cwd.resolve(CONFIG_RELATIVE_PATH))) {
            return cwd.resolve(CONFIG_RELATIVE_PATH);
        }
        Path parent = cwd.resolve("..").resolve(CONFIG_RELATIVE_PATH).normalize();
        return Files.isRegularFile(parent) ? parent : cwd.resolve(CONFIG_RELATIVE_PATH);
    }

    /**
     * 重读两级配置并原子替换快照。任何失败都降级为「0 hook + 错误信息」，不抛出——
     * hooks.json 损坏不能阻断 agent 启动/聊天（与 dsh「agent 仍启动」口径一致）。
     */
    public synchronized void reload() {
        Map<String, List<HookProtocol.MatcherGroup>> merged = new HashMap<>();
        String error = null;
        error = mergeFile(userConfigPath, merged, error);
        error = mergeFile(projectConfigPath, merged, error);
        int hooks = merged.values().stream()
                .mapToInt(groups -> groups.stream().mapToInt(g -> g.hooks().size()).sum())
                .sum();
        this.snapshot = Map.copyOf(merged);
        this.loadedAt = Instant.now();
        this.lastError = error;
        if (error != null) {
            log.warn("hooks 配置部分条目被跳过: {}", error);
        }
        log.info("hook 配置已加载: {} 个事件 / {} 条 hook（用户级 {}，项目级 {}）",
                merged.size(), hooks, userConfigPath, projectConfigPath);
    }

    /** 某事件的匹配条目（官方事件名；未配置返回空列表）。 */
    public List<HookProtocol.MatcherGroup> groupsFor(String eventName) {
        List<HookProtocol.MatcherGroup> groups = snapshot.get(eventName);
        return groups == null ? List.of() : groups;
    }

    /** 是否注册了任何 hook（无配置时链路零开销直通）。 */
    public boolean hasHooks() {
        return !snapshot.isEmpty();
    }

    public Path userConfigPath() {
        return userConfigPath;
    }

    public Path projectConfigPath() {
        return projectConfigPath;
    }

    public String loadedAt() {
        return loadedAt == null ? null : loadedAt.toString();
    }

    public String lastError() {
        return lastError;
    }

    /** 事件数 / hook 数（管理界面总览）。 */
    public int eventCount() {
        return snapshot.size();
    }

    public int hookCount() {
        return snapshot.values().stream()
                .mapToInt(groups -> groups.stream().mapToInt(g -> g.hooks().size()).sum())
                .sum();
    }

    /** 读单文件并入 merged（用户级在前项目级在后，同名事件条目叠加）。失败只记 error 不抛。 */
    private String mergeFile(Path file, Map<String, List<HookProtocol.MatcherGroup>> merged, String error) {
        if (!Files.isRegularFile(file)) {
            return error;
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(file.toFile());
        } catch (IOException e) {
            String msg = "读取失败 " + file + ": " + e.getMessage();
            return error == null ? msg : error + "；" + msg;
        }
        if (root == null || !root.isObject()) {
            String msg = file + " 顶层不是 JSON 对象，已跳过";
            return error == null ? msg : error + "；" + msg;
        }
        StringBuilder sb = error == null ? null : new StringBuilder(error);
        Iterator<Map.Entry<String, JsonNode>> it = root.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> entry = it.next();
            String event = canonicalEvent(entry.getKey());
            if (event == null) {
                sb = append(sb, file + " 事件「" + entry.getKey() + "」不受支持（支持 SessionStart/"
                        + "UserPromptSubmit/PreToolUse/PostToolUse/Stop），已跳过");
                continue;
            }
            List<HookProtocol.MatcherGroup> groups = parseGroups(file, entry.getValue(), sb);
            if (groups.isEmpty()) {
                continue;
            }
            merged.computeIfAbsent(event, k -> new ArrayList<>()).addAll(groups);
        }
        return sb == null ? error : sb.toString();
    }

    /** 解析事件的 matcher 组数组。 */
    private List<HookProtocol.MatcherGroup> parseGroups(Path file, JsonNode node, StringBuilder sb) {
        List<HookProtocol.MatcherGroup> groups = new ArrayList<>();
        if (node == null || !node.isArray()) {
            append(sb, file + " 事件条目不是数组，已跳过");
            return groups;
        }
        for (JsonNode group : node) {
            if (group == null || !group.isObject()) {
                continue;
            }
            String matcher = group.path("matcher").asText("");
            List<HookProtocol.CommandHook> hooks = new ArrayList<>();
            JsonNode hooksNode = group.get("hooks");
            if (hooksNode != null && hooksNode.isArray()) {
                for (JsonNode h : hooksNode) {
                    HookProtocol.CommandHook hook = parseHook(h);
                    if (hook != null) {
                        hooks.add(hook);
                    }
                }
            }
            if (!hooks.isEmpty()) {
                groups.add(new HookProtocol.MatcherGroup(matcher, List.copyOf(hooks)));
            }
        }
        return groups;
    }

    /** 单条 hook：只认 type=command 且 command 非空；timeout 解析失败回落默认。 */
    private HookProtocol.CommandHook parseHook(JsonNode h) {
        if (h == null || !h.isObject()) {
            return null;
        }
        String type = h.path("type").asText("command").trim().toLowerCase(Locale.ROOT);
        if (!"command".equals(type)) {
            append(null, "hook type=" + type + " 不支持（v2 仅 command），已跳过");
            return null;
        }
        String command = h.path("command").asText("").trim();
        if (command.isEmpty()) {
            return null;
        }
        Integer timeout = null;
        JsonNode t = h.get("timeout");
        if (t != null && t.canConvertToInt()) {
            timeout = t.asInt();
        }
        return new HookProtocol.CommandHook(command, timeout);
    }

    private static StringBuilder append(StringBuilder sb, String msg) {
        if (sb == null) {
            sb = new StringBuilder();
        }
        if (sb.length() > 0) {
            sb.append("；");
        }
        sb.append(msg);
        return sb;
    }

    /** 事件名归一：大小写/下划线不敏感映射到官方驼峰名；不支持返回 null（管理界面 test 端点复用）。 */
    public static String canonicalEventForTest(String raw) {
        return canonicalEvent(raw);
    }

    /** 事件名归一：大小写/下划线不敏感映射到官方驼峰名；不支持返回 null。 */
    static String canonicalEvent(String raw) {
        if (raw == null) {
            return null;
        }
        String key = raw.trim().replace("_", "").toLowerCase(Locale.ROOT);
        return switch (key) {
            case "sessionstart" -> HookEvent.SESSION_START;
            case "userpromptsubmit" -> HookEvent.USER_PROMPT_SUBMIT;
            case "pretooluse" -> HookEvent.PRE_TOOL_USE;
            case "posttooluse" -> HookEvent.POST_TOOL_USE;
            case "stop" -> HookEvent.STOP;
            default -> null;
        };
    }
}
