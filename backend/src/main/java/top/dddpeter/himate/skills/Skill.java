package top.dddpeter.himate.skills;

import java.nio.file.Path;

/**
 * 已加载的技能（标准 Agent Skills 格式：子目录内含 SKILL.md，YAML frontmatter 声明 name/description）。
 *
 * @param name          技能名（frontmatter name，缺省用目录名）
 * @param description   技能描述（frontmatter description，供模型判断何时加载）
 * @param skillMdPath   SKILL.md 文件路径（正文按需读取）
 * @param sourceDirName 来源目录标记（agents / himate），便于日志与去重提示
 */
public record Skill(String name, String description, Path skillMdPath, String sourceDirName) {
}
