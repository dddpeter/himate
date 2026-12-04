package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.skills.Skill;
import top.dddpeter.himate.skills.SkillRegistry;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 技能管理端点（PLAN-V3 R4）：列出已安装技能、启用/禁用、重新扫描目录。
 *
 * <p>禁用名单由 {@link SkillRegistry} 持久化到 app_config；技能清单是每请求注入的，
 * 因此启停保存后下一轮对话立即生效，无需重启。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class SkillController {

    private static final Logger log = LoggerFactory.getLogger(SkillController.class);

    private final SkillRegistry registry;

    public SkillController(SkillRegistry registry) {
        this.registry = registry;
    }

    /** 已安装技能列表（含启用状态）。 */
    @GetMapping("/skills")
    public Map<String, Object> list() {
        return snapshot();
    }

    /** 重新扫描技能目录（新增/删除技能后使用）。 */
    @PostMapping("/skills/rescan")
    public Map<String, Object> rescan() {
        List<Skill> rescanned = registry.rescan();
        Map<String, Object> m = snapshot();
        m.put("ok", true);
        m.put("message", "已重新扫描：" + rescanned.size() + " 个技能");
        return m;
    }

    /** 启用/禁用技能。body: {"enabled": true|false} */
    @PutMapping("/skills/{name}")
    public Map<String, Object> setEnabled(@PathVariable String name, @RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("enabled");
        if (raw == null) {
            return Map.of("ok", false, "error", "缺少 enabled 参数");
        }
        boolean enabled = Boolean.parseBoolean(String.valueOf(raw));
        try {
            boolean now = registry.setEnabled(name, enabled);
            Map<String, Object> m = snapshot();
            m.put("ok", true);
            m.put("name", name);
            m.put("enabled", now);
            m.put("message", (now ? "已启用" : "已禁用") + "技能「" + name + "」，下一轮对话生效");
            return m;
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", e.getMessage());
        }
    }

    private Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("skills", registry.describe());
        m.put("total", registry.list().size());
        m.put("active", registry.active().size());
        return m;
    }
}