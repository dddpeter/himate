package top.dddpeter.himate.controller;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.templates.PromptTemplateStore;

import java.util.List;
import java.util.Map;

/**
 * 提示词模板管理端点：前端聊天页模板卡片库的用户增量存取。
 *
 * <p>GET 返回持久化的用户增量（自定义/覆盖/隐藏标记），内置模板在前端静态定义，
 * 合并逻辑也在前端；PUT 为整体覆盖写（前端保存中禁写入口来串行化）。
 * 校验违规与落盘失败均返回 {@code {ok:false, error:中文原因}}，不抛 500。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class PromptTemplateController {

    private static final Logger log = LoggerFactory.getLogger(PromptTemplateController.class);

    private final PromptTemplateStore store;

    public PromptTemplateController(PromptTemplateStore store) {
        this.store = store;
    }

    /** PUT 请求体：{templates:[...]}。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TemplatesPayload(List<PromptTemplateStore.StoredTemplate> templates) {
    }

    /** 用户增量模板列表（自定义/内置覆盖/隐藏标记）。 */
    @GetMapping("/prompt-templates")
    public Map<String, Object> getPromptTemplates() {
        return Map.of("templates", store.load());
    }

    /** 覆盖写模板用户增量；校验通过后原子落盘。 */
    @PutMapping("/prompt-templates")
    public Map<String, Object> putPromptTemplates(@RequestBody TemplatesPayload payload) {
        List<PromptTemplateStore.StoredTemplate> normalized;
        try {
            normalized = store.normalize(payload == null ? null : payload.templates());
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", e.getMessage());
        }
        try {
            store.save(normalized);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("提示词模板保存失败: {}", msg);
            return Map.of("ok", false, "error", "保存失败：" + msg);
        }
        return Map.of("ok", true, "templates", normalized);
    }
}
