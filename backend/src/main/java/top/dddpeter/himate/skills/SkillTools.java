package top.dddpeter.himate.skills;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 暴露给 LLM 的技能加载工具。
 *
 * <p>system prompt 中只注入技能清单（见 {@link SkillRegistry#promptSection()}），
 * 模型判断相关后调用 {@link #loadSkill(String)} 拉取全文指令，避免 token 浪费。
 */
@Component
public class SkillTools {

    private static final Logger log = LoggerFactory.getLogger(SkillTools.class);

    private final SkillRegistry registry;

    public SkillTools(SkillRegistry registry) {
        this.registry = registry;
    }

    @Tool("加载指定技能的完整指令内容。仅当系统提示的【可用技能】清单中存在该技能、"
            + "且当前任务与技能描述相关时调用；加载后严格遵循技能中的指令执行。")
    public String loadSkill(@P("技能名称，必须与【可用技能】清单中的名称完全一致") String name) {
        log.info("loadSkill: {}", name);
        String body = registry.loadBody(name);
        if (body == null) {
            if (registry.exists(name)) {
                return "技能「" + name + "」已被禁用，不可使用（可在 设置 → Skill 中启用）。";
            }
            return "未找到技能「" + name + "」。请确认名称与【可用技能】清单一致。";
        }
        return body;
    }
}
