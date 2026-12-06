package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import top.dddpeter.himate.skills.Skill;
import top.dddpeter.himate.skills.SkillInstaller;
import top.dddpeter.himate.skills.SkillRegistry;

import java.io.IOException;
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
    private final SkillInstaller installer;

    public SkillController(SkillRegistry registry, SkillInstaller installer) {
        this.registry = registry;
        this.installer = installer;
    }

    /** 已安装技能列表（含启用状态）。 */
    @GetMapping("/skills")
    public Map<String, Object> list() {
        return snapshot();
    }

    /**
     * 上传安装技能：multipart {@code file=.zip|SKILL.md}，{@code overwrite=true} 覆盖同名技能。
     *
     * <p>安装到 {@link SkillInstaller#installRoot()} 后立即重扫，下一轮对话即可见（skills 清单每请求实时生成）。
     */
    @PostMapping("/skills/install")
    public Map<String, Object> install(@RequestParam("file") MultipartFile file,
                                       @RequestParam(value = "overwrite", required = false, defaultValue = "false")
                                       boolean overwrite) {
        SkillInstaller.Installed installed;
        try {
            installed = installer.install(file, overwrite);
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", e.getMessage());
        } catch (IllegalStateException e) {
            return Map.of("ok", false, "error", e.getMessage());
        } catch (IOException e) {
            log.warn("技能安装失败: {}", e.getMessage());
            return Map.of("ok", false, "error", "安装失败：" + e.getMessage());
        }
        registry.rescan();
        Map<String, Object> m = snapshot();
        m.put("ok", true);
        m.put("installed", Map.of(
                "name", installed.name(),
                "dir", installed.dir(),
                "files", installed.files(),
                "overwritten", installed.overwritten()));
        m.put("installRoot", installer.installRoot().toString());
        m.put("message", "已安装技能「" + installed.name() + "」，下一轮对话生效");
        return m;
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
        m.put("roots", registry.roots().stream().map(p -> p.toString()).toList());
        m.put("defaults", registry.defaults());
        return m;
    }

    // ==================== 默认技能（新会话自动套用） ====================

    /**
     * 设置默认技能名单：请求未指定技能时自动套用（新会话默认开启 ADHD 模式即在此配置）。
     * body: {"skills": ["i-have-adhd"]}；空数组/缺省 = 清空。
     */
    @PutMapping("/skills/defaults")
    public Map<String, Object> setDefaults(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("skills");
        java.util.List<String> names = new java.util.ArrayList<>();
        if (raw instanceof java.util.List<?> list) {
            for (Object o : list) {
                if (o != null) {
                    names.add(String.valueOf(o));
                }
            }
        }
        try {
            java.util.List<String> now = registry.setDefaults(names);
            Map<String, Object> m = snapshot();
            m.put("ok", true);
            m.put("defaults", now);
            m.put("message", now.isEmpty()
                    ? "已清空默认技能，新会话不再自动套用"
                    : "已设置默认技能 " + now + "，新会话自动套用（下一轮对话生效）");
            return m;
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", e.getMessage());
        }
    }
}
