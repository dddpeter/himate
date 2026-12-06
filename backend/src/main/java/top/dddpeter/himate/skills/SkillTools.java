package top.dddpeter.himate.skills;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 暴露给 LLM 的技能工具。
 *
 * <p>调用流程（PLAN-V3 R4 + 本轮优化）：
 * <ol>
 *   <li>system prompt 只注入「名称 + 截断描述」清单，避免几十个技能撑大上下文；</li>
 *   <li>模型判断相关后 {@link #loadSkill(String)} 拉取 SKILL.md 正文；</li>
 *   <li>技能提到的 references/、scripts/ 等文件用 {@link #readSkillResource(String, String)} 按需读取，
 *       不必一次把整个技能包塞进上下文。</li>
 * </ol>
 *
 * <p>名称匹配忽略大小写与首尾空白；找不到时回列表名，帮助模型自我纠正而不是直接放弃。
 */
@Component
public class SkillTools {

    private static final Logger log = LoggerFactory.getLogger(SkillTools.class);

    /** 报错提示里最多列出的技能数。 */
    private static final int MAX_SUGGESTIONS = 15;

    private final SkillRegistry registry;

    public SkillTools(SkillRegistry registry) {
        this.registry = registry;
    }

    @Tool("加载指定技能的完整指令内容。仅当系统提示的【可用技能】清单中存在该技能、"
            + "且当前任务与技能描述相关时调用；加载后严格遵循技能中的指令执行。")
    public String loadSkill(@P("技能名称，必须与【可用技能】清单中的名称一致") String name) {
        log.debug("loadSkill: {}", name);
        if (name == null || name.isBlank()) {
            return "请提供要加载的技能名称。当前可用技能：" + suggestions();
        }
        Skill skill = registry.find(name);
        if (skill == null) {
            return "未找到技能「" + name.trim() + "」。当前可用技能：" + suggestions()
                    + "。请用清单中的名称重新调用 loadSkill。";
        }
        if (!registry.isEnabled(skill.name())) {
            return "技能「" + skill.name() + "」已被禁用，不可使用（可在 设置 → Skill 中启用）。";
        }
        String body = registry.loadBody(skill.name());
        if (body == null || body.isBlank()) {
            return "技能「" + skill.name() + "」的 SKILL.md 读取失败或为空，请检查技能目录是否完整。";
        }
        log.debug("技能正文已加载: {} ({} chars)", skill.name(), body.length());
        return body + footer(skill.name());
    }

    @Tool("读取已加载技能目录内的附带文件（references/、scripts/、模板等文本文件）。"
            + "仅当技能正文提到这些文件、且确实需要其内容时调用；path 为相对技能目录的路径。")
    public String readSkillResource(
            @P("技能名称，与【可用技能】清单一致") String name,
            @P("相对技能目录的文件路径，如 references/api.md") String path) {
        log.debug("readSkillResource: {} / {}", name, path);
        if (name == null || name.isBlank() || path == null || path.isBlank()) {
            return "请同时提供技能名称与相对路径。";
        }
        Skill skill = registry.find(name);
        if (skill == null) {
            return "未找到技能「" + name.trim() + "」。当前可用技能：" + suggestions();
        }
        if (!registry.isEnabled(skill.name())) {
            return "技能「" + skill.name() + "」已被禁用，不可读取其文件。";
        }
        try {
            String content = registry.readResource(skill.name(), path);
            if (content == null) {
                return "技能「" + skill.name() + "」不可用。";
            }
            return content;
        } catch (IllegalArgumentException | IllegalStateException e) {
            return e.getMessage();
        }
    }

    /** 正文末尾附带上附带文件清单，模型不必先试探路径。 */
    private String footer(String name) {
        List<String> resources = registry.resources(name);
        if (resources.isEmpty()) {
            return "\n\n（技能目录：仅 SKILL.md，无附带文件。）";
        }
        String list = resources.size() > MAX_SUGGESTIONS
                ? String.join("、", resources.subList(0, MAX_SUGGESTIONS)) + " 等 " + resources.size() + " 个"
                : String.join("、", resources);
        return "\n\n（技能附带文件，需要时用 readSkillResource(\"" + name + "\", \"<path>\") 读取："
                + list + "）";
    }

    /** 可用技能名（只列启用的；过多时截断并给总数）。 */
    private String suggestions() {
        List<String> names = registry.active().stream().map(Skill::name).toList();
        if (names.isEmpty()) {
            return "（当前没有启用的技能）";
        }
        if (names.size() <= MAX_SUGGESTIONS) {
            return String.join("、", names);
        }
        return String.join("、", names.subList(0, MAX_SUGGESTIONS)) + " 等 " + names.size() + " 个";
    }
}
