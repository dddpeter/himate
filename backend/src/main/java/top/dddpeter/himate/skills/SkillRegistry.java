package top.dddpeter.himate.skills;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 技能注册表：扫描技能目录（默认 ~/.agents/skills 与 ~/.himate/skills），
 * 收集每个技能的 name/description 元数据；SKILL.md 正文由 {@link SkillTools} 按需读取。
 *
 * <p>目录可通过 {@code skills.dirs}（逗号分隔）覆盖。单个技能解析失败不阻断启动。
 *
 * <p><b>启停（PLAN-V3 R4）</b>：禁用名单存 SQLite {@code app_config}（键 {@code skills.disabled}）。
 * 被禁用的技能不进入 system prompt 清单、{@link #loadBody(String)} 返回 null；
 * 因为清单是每请求实时生成的（{@link #promptSection()}），改完立即生效，无需重启或重建 assistant。
 * {@link #rescan()} 重新扫描目录（新增/删除技能后使用），禁用名单保留仍存在的技能项。
 */
@Component
public class SkillRegistry {

    private static final Logger log = LoggerFactory.getLogger(SkillRegistry.class);

    /** 默认技能根目录（用户家目录相对路径）。 */
    static final List<String> DEFAULT_DIRS = List.of(".agents/skills", ".himate/skills");
    /** 禁用名单在 app_config 中的键（JSON 字符串数组）。 */
    public static final String DISABLED_KEY = "skills.disabled";
    /** 默认技能在 app_config 中的键（JSON 字符串数组）。 */
    public static final String DEFAULT_KEY = "skills.default";
    /** 技能清单里单个描述的最大展示长度（超出截断，避免 prompt 膨胀）。 */
    static final int MAX_PROMPT_DESCRIPTION = 160;
    /** 单个附带文件可读上限（readSkillResource）。 */
    static final long MAX_RESOURCE_BYTES = 512 * 1024;
    /** 允许 readSkillResource 读取的文本扩展名。 */
    private static final List<String> TEXT_EXTENSIONS = List.of(
            ".md", ".markdown", ".txt", ".json", ".jsonl", ".yaml", ".yml", ".csv",
            ".xml", ".html", ".css", ".js", ".ts", ".tsx", ".py", ".sh", ".ps1", ".bat",
            ".java", ".go", ".sql", ".toml", ".ini", ".env");

    /**
     * 不读进上下文的密钥类文件。第三方技能包自带这些时，内容会原样进入模型输入（进而发往云端）；
     * 模板类（.env.example 等）是示例，放行。
     */
    private static boolean isSecretFile(String lowerName) {
        if (lowerName.equals(".pem") || lowerName.endsWith(".pem") || lowerName.endsWith(".key")
                || lowerName.endsWith(".p12") || lowerName.endsWith(".pfx")) {
            return true;
        }
        return lowerName.equals(".env") || lowerName.startsWith(".env.")
                && !List.of(".example", ".sample", ".template").stream().anyMatch(lowerName::endsWith);
    }

    private final List<Path> roots;
    private final top.dddpeter.himate.db.SessionMetaStore store;
    private final ObjectMapper mapper;
    private volatile List<Skill> skills;
    private final Set<String> disabled = ConcurrentHashMap.newKeySet();
    /** 默认技能名单：请求未指定技能时自动套用（每请求实时读取，启停/重扫即时生效）。 */
    private volatile Set<String> defaultSkills = Set.of();

    @Autowired
    public SkillRegistry(Environment env,
                         top.dddpeter.himate.db.SessionMetaStore store,
                         ObjectMapper mapper) {
        this.roots = resolveDirs(env);
        this.store = store;
        this.mapper = mapper;
        this.skills = scan(roots);
        loadDisabled();
        loadDefaults();
        log.info("技能扫描完成：共加载 {} 个技能（启用 {}）{}", skills.size(), active().size(),
                skills.stream().map(Skill::name).toList());
    }

    /** 测试/无持久化模式：禁用名单只存内存。 */
    public SkillRegistry(Environment env) {
        this.roots = resolveDirs(env);
        this.store = null;
        this.mapper = new ObjectMapper();
        this.skills = scan(roots);
    }

    /** 已安装技能全量（含禁用的，按名称排序）——管理界面用。 */
    public List<Skill> list() {
        return skills;
    }

    /** 实际生效（未被禁用）的技能，按名称排序。 */
    public List<Skill> active() {
        return skills.stream().filter(s -> !disabled.contains(s.name())).toList();
    }

    /** 技能是否启用（不存在视为 false；名称忽略大小写）。 */
    public boolean isEnabled(String name) {
        Skill skill = find(name);
        return skill != null && !disabled.contains(skill.name());
    }

    public boolean exists(String name) {
        return find(name) != null;
    }

    /**
     * 按名称查找技能：先精确匹配，再忽略大小写与首尾空白匹配（模型偶尔写错大小写）。
     *
     * @return 未找到返回 null
     */
    public Skill find(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        String wanted = name.trim();
        return skills.stream()
                .filter(s -> s.name().equals(wanted))
                .findFirst()
                .orElseGet(() -> skills.stream()
                        .filter(s -> s.name().equalsIgnoreCase(wanted))
                        .findFirst()
                        .orElse(null));
    }

    /** 当前禁用名单（快照）。 */
    public Set<String> disabled() {
        return Set.copyOf(disabled);
    }

    /**
     * 启用/禁用技能并持久化。
     *
     * @return 变更后的启用状态
     * @throws IllegalArgumentException 技能不存在
     */
    public boolean setEnabled(String name, boolean enabled) {
        Skill skill = find(name);
        if (skill == null) {
            throw new IllegalArgumentException("技能不存在：" + name);
        }
        String canonical = skill.name();
        boolean changed = enabled ? disabled.remove(canonical) : disabled.add(canonical);
        if (changed) {
            persistDisabled();
            log.info("技能{}: {}（当前启用 {} 个）", enabled ? "启用" : "禁用", canonical, active().size());
        }
        return isEnabled(canonical);
    }

    /** 重新扫描技能目录；禁用名单保留仍存在的技能。 */
    public synchronized List<Skill> rescan() {
        List<Skill> rescanned = scan(roots);
        this.skills = rescanned;
        Set<String> names = presentNames(rescanned);
        boolean pruned = disabled.retainAll(names);
        if (pruned) {
            persistDisabled();
        }
        // 默认技能名单同步修剪：已卸载的技能不再作为默认（持久化名单保留原项，与禁用名单同口径）
        Set<String> effectiveDefaults = new LinkedHashSet<>(defaultSkills);
        effectiveDefaults.retainAll(names);
        this.defaultSkills = Set.copyOf(effectiveDefaults);
        log.info("技能重扫完成：共 {} 个（启用 {}）{}", rescanned.size(), active().size(),
                rescanned.stream().map(Skill::name).toList());
        return rescanned;
    }

    /** 按名称加载技能正文（SKILL.md 去掉 frontmatter 后的指令部分）；禁用或不存在返回 null。 */
    public String loadBody(String name) {
        Skill skill = find(name);
        if (skill == null || !isEnabled(skill.name())) {
            return null;
        }
        return readBody(skill).orElse(null);
    }

    /** 技能目录（SKILL.md 所在目录）；不存在返回 null。 */
    public Path dirOf(String name) {
        Skill skill = find(name);
        if (skill == null) {
            return null;
        }
        return skill.skillMdPath().getParent();
    }

    /**
     * 读取技能目录内的附带文件（references/、scripts/ 等），按需加载避免一次拉全文。
     *
     * <p>路径必须相对技能目录且不越界；只允许文本类扩展名，单文件 ≤512KB。
     *
     * @return 文件文本；技能不存在或已禁用返回 null
     * @throws IllegalArgumentException 路径非法/为空
     * @throws IllegalStateException    文件不存在、过大或非文本类型
     */
    public String readResource(String name, String relativePath) {
        Skill skill = find(name);
        if (skill == null || !isEnabled(skill.name())) {
            return null;
        }
        if (relativePath == null || relativePath.isBlank()) {
            throw new IllegalArgumentException("文件路径为空");
        }
        Path dir = skill.skillMdPath().getParent().toAbsolutePath().normalize();
        Path rel = Path.of(relativePath.trim().replace('\\', '/')).normalize();
        if (rel.isAbsolute() || rel.startsWith("..") || rel.toString().isBlank() || rel.toString().equals(".")) {
            throw new IllegalArgumentException("只能读取技能目录内的相对路径：" + relativePath);
        }
        Path target = dir.resolve(rel).normalize();
        if (!target.startsWith(dir)) {
            throw new IllegalArgumentException("路径越界：" + relativePath);
        }
        if (!Files.isRegularFile(target)) {
            throw new IllegalStateException("技能「" + skill.name() + "」内不存在文件：" + relativePath
                    + "（可用文件：" + String.join("、", resources(skill.name())) + "）");
        }
        String fileName = target.getFileName().toString().toLowerCase();
        boolean textual = TEXT_EXTENSIONS.stream().anyMatch(fileName::endsWith);
        if (!textual) {
            throw new IllegalStateException("仅支持读取文本类文件（md/txt/json/yaml/py/js/sh 等）：" + relativePath);
        }
        if (isSecretFile(fileName)) {
            throw new IllegalStateException("出于安全考虑，不读取密钥类文件（.env / *.pem / *.key 等）：" + relativePath);
        }
        try {
            long size = Files.size(target);
            if (size > MAX_RESOURCE_BYTES) {
                throw new IllegalStateException("文件超过 512KB 上限，请改用 shell 命令分段查看：" + relativePath);
            }
            return Files.readString(target, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取失败：" + e.getMessage());
        }
    }

    /** 技能目录内的附带文件（相对路径，最多 200 条，不含 SKILL.md）。 */
    public List<String> resources(String name) {
        Skill skill = find(name);
        if (skill == null) {
            return List.of();
        }
        Path dir = skill.skillMdPath().getParent();
        try (var stream = Files.walk(dir, 4)) {
            return stream.filter(Files::isRegularFile)
                    .map(p -> dir.relativize(p).toString().replace('\\', '/'))
                    .filter(p -> !p.equalsIgnoreCase("SKILL.md"))
                    .sorted()
                    .limit(200)
                    .toList();
        } catch (IOException e) {
            log.warn("技能资源枚举失败 {}: {}", name, e.getMessage());
            return List.of();
        }
    }

    /** 生成注入 system prompt 的技能清单段落（仅启用技能）；无启用技能时返回空串。 */
    public String promptSection() {
        List<Skill> usable = active();
        if (usable.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("""
                【可用技能】
                以下是已安装的技能。当用户请求与某技能描述相关时，先调用 loadSkill(name) 加载该技能全文，并严格遵循其中的指令执行任务：
                技能若提到 references/、scripts/ 等附带文件，用 readSkillResource(name, path) 按需读取，不要一次加载无关内容。
                """);
        for (Skill s : usable) {
            sb.append("- ").append(s.name());
            if (!s.description().isBlank()) {
                sb.append("：").append(shorten(s.description(), MAX_PROMPT_DESCRIPTION));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** 描述截断：清单只用于判断相关性，截断避免几十个技能把 system prompt 撑大。 */
    private static String shorten(String text, int max) {
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= max ? flat : flat.substring(0, max) + "…";
    }

    // ==================== 持久化 ====================

    private void loadDisabled() {
        if (store == null) {
            return;
        }
        String raw = store.getConfig(DISABLED_KEY);
        if (raw == null || raw.isBlank()) {
            return;
        }
        try {
            String[] names = mapper.readValue(raw, String[].class);
            Set<String> present = presentNames(skills);
            for (String n : names) {
                if (n != null && present.contains(n)) {
                    disabled.add(n);
                }
            }
        } catch (Exception e) {
            log.warn("禁用技能名单解析失败（按全部启用处理）: {}", e.getMessage());
        }
    }

    private void persistDisabled() {
        if (store == null) {
            return;
        }
        try {
            store.putConfig(DISABLED_KEY, mapper.writeValueAsString(disabled.stream().sorted().toList()));
        } catch (Exception e) {
            log.warn("禁用技能名单保存失败: {}", e.getMessage());
        }
    }

    private static Set<String> presentNames(List<Skill> list) {
        Set<String> set = new LinkedHashSet<>();
        list.forEach(s -> set.add(s.name()));
        return set;
    }

    /** 扫描根目录（绝对路径），供运行环境展示。 */
    public List<Path> roots() {
        List<Path> out = new ArrayList<>();
        for (Path root : roots) {
            out.add(root.toAbsolutePath().normalize());
        }
        return out;
    }

    // ==================== 扫描 ====================

    private static List<Path> resolveDirs(Environment env) {
        String configured = env.getProperty("skills.dirs");
        List<String> raw = (configured == null || configured.isBlank())
                ? DEFAULT_DIRS : List.of(configured.split(","));
        String home = System.getProperty("user.home");
        return raw.stream().map(String::trim).filter(s -> !s.isEmpty())
                .map(dir -> dir.startsWith("~") ? Path.of(home, dir.substring(1)) : Path.of(dir))
                .toList();
    }

    /** 扫描各技能根目录下的技能子目录；同名技能先到先得。 */
    private static List<Skill> scan(List<Path> roots) {
        Map<String, Skill> byName = new LinkedHashMap<>();
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                log.info("技能目录不存在，跳过: {}", root);
                continue;
            }
            String sourceLabel = root.getFileName() != null
                    ? root.getParent().getFileName() + "/" + root.getFileName() : root.toString();
            List<Path> skillDirs;
            try (var stream = Files.list(root)) {
                skillDirs = stream.filter(Files::isDirectory)
                .sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
            } catch (IOException e) {
                log.warn("技能目录读取失败 {}: {}", root, e.getMessage());
                continue;
            }
            for (Path dir : skillDirs) {
                Path skillMd = dir.resolve("SKILL.md");
                if (!Files.isRegularFile(skillMd)) {
                    continue;
                }
                Map<String, String> meta = parseFrontmatter(skillMd);
                String name = meta.getOrDefault("name", dir.getFileName().toString());
                Skill skill = new Skill(name, meta.getOrDefault("description", ""), skillMd, sourceLabel);
                Skill prev = byName.putIfAbsent(name, skill);
                if (prev != null) {
                    log.warn("技能名重复：{}（来自 {}）被忽略，保留 {}", name, sourceLabel, prev.sourceDirName());
                }
            }
        }
        return byName.values().stream().sorted(Comparator.comparing(Skill::name)).toList();
    }

    /** 解析 SKILL.md 的 YAML frontmatter；无 frontmatter 或解析失败返回空 Map。 */
    static Map<String, String> parseFrontmatter(Path skillMd) {
        String content;
        try {
            content = Files.readString(skillMd, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return Map.of();
        }
        if (!content.startsWith("---")) {
            return Map.of();
        }
        int end = content.indexOf("\n---", 3);
        if (end < 0) {
            return Map.of();
        }
        String yaml = content.substring(3, end);
        try {
            Object parsed = new Yaml().load(yaml);
            if (!(parsed instanceof Map<?, ?> map)) {
                return Map.of();
            }
            Map<String, String> result = new HashMap<>();
            map.forEach((k, v) -> result.put(String.valueOf(k), v == null ? "" : String.valueOf(v).trim()));
            return result;
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** 读取 SKILL.md 正文（跳过 frontmatter）；失败返回 empty。 */
    private static java.util.Optional<String> readBody(Skill skill) {
        try {
            String content = Files.readString(skill.skillMdPath(), StandardCharsets.UTF_8);
            if (content.startsWith("---")) {
                int end = content.indexOf("\n---", 3);
                if (end >= 0) {
                    int bodyStart = content.indexOf('\n', end + 1);
                    content = bodyStart >= 0 ? content.substring(bodyStart + 1) : "";
                }
            }
            return java.util.Optional.of(content.strip());
        } catch (IOException e) {
            return java.util.Optional.empty();
        }
    }

    /** 管理界面用的技能视图（含启用状态）。 */
    public List<Map<String, Object>> describe() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Skill s : skills) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", s.name());
            m.put("description", s.description());
            m.put("source", s.sourceDirName());
            m.put("enabled", !disabled.contains(s.name()));
            m.put("isDefault", defaultSkills.contains(s.name()));
            out.add(m);
        }
        return out;
    }

    // ==================== 默认技能（新会话自动套用） ====================

    /** 当前默认技能名单（快照，按名称排序）。 */
    public List<String> defaults() {
        return defaultSkills.stream().sorted().toList();
    }

    /**
     * 设置默认技能名单并持久化。
     *
     * @param names 技能名称清单；空/ null = 清空默认技能
     * @return 变更后的默认技能名单（已过滤不存在或已禁用的技能）
     * @throws IllegalArgumentException 任一技能不存在
     */
    public List<String> setDefaults(java.util.List<String> names) {
        Set<String> validated = new LinkedHashSet<>();
        if (names != null) {
            for (String n : names) {
                if (n == null || n.isBlank()) {
                    continue;
                }
                Skill skill = find(n);
                if (skill == null) {
                    throw new IllegalArgumentException("技能不存在：" + n);
                }
                validated.add(skill.name());
            }
        }
        this.defaultSkills = Set.copyOf(validated);
        persistDefaults();
        log.info("默认技能已更新: {}（{} 个）", defaults(), defaultSkills.size());
        return defaults();
    }

    /** 请求未指定技能时应套用的默认技能：过滤已禁用/已卸载的，保持传入顺序。 */
    public java.util.List<String> effectiveDefaults() {
        if (defaultSkills.isEmpty()) {
            return java.util.List.of();
        }
        return defaultSkills.stream()
                .filter(this::isEnabled)
                .sorted()
                .toList();
    }

    private void loadDefaults() {
        if (store == null) {
            return;
        }
        String raw = store.getConfig(DEFAULT_KEY);
        if (raw == null || raw.isBlank()) {
            return;
        }
        try {
            String[] names = mapper.readValue(raw, String[].class);
            Set<String> present = presentNames(skills);
            Set<String> loaded = new LinkedHashSet<>();
            for (String n : names) {
                if (n != null && present.contains(n)) {
                    loaded.add(n);
                }
            }
            this.defaultSkills = Set.copyOf(loaded);
        } catch (Exception e) {
            log.warn("默认技能名单解析失败（按空处理）: {}", e.getMessage());
        }
    }

    private void persistDefaults() {
        if (store == null) {
            return;
        }
        try {
            store.putConfig(DEFAULT_KEY, mapper.writeValueAsString(defaultSkills.stream().sorted().toList()));
        } catch (Exception e) {
            log.warn("默认技能名单保存失败: {}", e.getMessage());
        }
    }
}
