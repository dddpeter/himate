package top.dddpeter.himate.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import top.dddpeter.himate.templates.PromptTemplateStore;
import top.dddpeter.himate.templates.PromptTemplateStore.StoredTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PromptTemplateController 端点测试（@TempDir 隔离真实 ~/.himate，不起 Spring 容器）。
 *
 * <p>覆盖：GET 空/非空、PUT 正常落盘、校验违规返回 ok:false 且文件不被破坏。
 */
class PromptTemplateControllerTest {

    @TempDir
    Path tempDir;

    private PromptTemplateController newController() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("himate.memory-dir", tempDir.toString());
        return new PromptTemplateController(new PromptTemplateStore(env));
    }

    @SuppressWarnings("unchecked")
    private static List<StoredTemplate> templates(Map<String, Object> result, String key) {
        return (List<StoredTemplate>) result.get(key);
    }

    @Test
    void getReturnsEmptyListWhenNothingStored() {
        Map<String, Object> result = newController().getPromptTemplates();
        assertTrue(templates(result, "templates").isEmpty());
    }

    @Test
    void putPersistsAndEchoesNormalizedList() {
        PromptTemplateController c = newController();
        Map<String, Object> result = c.putPromptTemplates(new PromptTemplateController.TemplatesPayload(
                List.of(new StoredTemplate(" my-tpl ", " 📌 ", " 标题 ", " 说明 ", " 正文 ", false))));
        assertTrue((Boolean) result.get("ok"));
        List<StoredTemplate> echoed = templates(result, "templates");
        assertEquals(1, echoed.size());
        assertEquals("my-tpl", echoed.get(0).id());
        // 落盘可见
        assertEquals("my-tpl", templates(c.getPromptTemplates(), "templates").get(0).id());
    }

    @Test
    void putInvalidEntryRejectedAndFileUntouched() {
        PromptTemplateController c = newController();
        assertTrue((Boolean) c.putPromptTemplates(new PromptTemplateController.TemplatesPayload(
                List.of(new StoredTemplate("good", "", "标题", "", "正文", false)))).get("ok"));
        Map<String, Object> bad = c.putPromptTemplates(new PromptTemplateController.TemplatesPayload(
                List.of(new StoredTemplate("", "", "无 id 条目", "", "正文", false))));
        assertFalse((Boolean) bad.get("ok"));
        assertTrue(String.valueOf(bad.get("error")).contains("id 不能为空"));
        // 原有数据未被破坏
        assertEquals("good", templates(c.getPromptTemplates(), "templates").get(0).id());
    }

    @Test
    void putPayloadCanCarryHiddenMarkers() throws Exception {
        PromptTemplateController c = newController();
        Map<String, Object> result = c.putPromptTemplates(new PromptTemplateController.TemplatesPayload(
                List.of(new StoredTemplate("tdd", null, null, null, null, true))));
        assertTrue((Boolean) result.get("ok"));
        String json = Files.readString(tempDir.resolve("prompt-templates.json"), StandardCharsets.UTF_8);
        assertTrue(json.contains("\"hidden\":true"));
    }

    @Test
    void putNullTemplatesTreatedAsEmpty() {
        PromptTemplateController c = newController();
        Map<String, Object> result = c.putPromptTemplates(new PromptTemplateController.TemplatesPayload(null));
        assertTrue((Boolean) result.get("ok"));
        assertTrue(templates(c.getPromptTemplates(), "templates").isEmpty());
    }
}
