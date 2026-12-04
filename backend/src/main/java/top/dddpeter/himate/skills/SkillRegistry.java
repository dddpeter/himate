package top.dddpeter.himate.skills;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.List;
import java.util.Map;

/**
 * 技能注册表：启动时扫描技能目录（默认 ~/.agents/skills 与 ~/.himate/skills），
 * 收集每个技能的 name/description 元数据；SKILL.md 正文由 {@link SkillTools} 按需读取。
 *
 * <p>目录可通过 {@code skills.dirs}（逗号分隔）覆盖。单个技能解析失败不阻断启动。
 */
@Component
public class SkillRegistry {

    private static final Logger log = LoggerFactory.getLogger(SkillRegistry.class);

    /** 默认技能根目录（用户家目录相对路径）。 */
    static final List<String> DEFAULT_DIRS = List.of(".agents/skills", ".himate/skills");

    private final List<Skill> skills;

    public SkillRegistry(Environment env) {
        this.skills = scan(resolveDirs(env));
        log.info("技能扫描完成：共加载 {} 个技能 {}", skills.size(),
                skills.stream().map(Skill::name).toList());
    }

    /** 已加载技能列表（按名称排序）。 */
    public List<Skill> list() {
        return skills;
    }

    /** 按名称加载技能正文（SKILL.md 去掉 frontmatter 后的指令部分）。 */
    public String loadBody(String name) {
        return skills.stream()
                .filter(s -> s.name().equalsIgnoreCase(name))
                .findFirst()
                .flatMap(SkillRegistry::readBody)
                .orElse(null);
    }

    /** 生成注入 system prompt 的技能清单段落；无技能时返回空串。 */
    public String promptSection() {
        if (skills.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("""
                【可用技能】
                以下是已安装的技能。当用户请求与某技能描述相关时，先调用 loadSkill(name) 加载该技能全文，并严格遵循其中的指令执行任务：
                """);
        for (Skill s : skills) {
            sb.append("- ").append(s.name());
            if (!s.description().isBlank()) {
                sb.append("：").append(s.description());
            }
            sb.append('\n');
        }
        return sb.toString();
    }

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
                skillDirs = stream.filter(Files::isDirectory).sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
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
}
