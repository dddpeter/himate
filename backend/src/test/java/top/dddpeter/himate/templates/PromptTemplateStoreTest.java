package top.dddpeter.himate.templates;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import top.dddpeter.himate.templates.PromptTemplateStore.StoredTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PromptTemplateStore 落盘与校验测试（@TempDir 隔离真实 ~/.himate）。
 *
 * <p>覆盖：往返读写、normalize 各拒绝分支、隐藏标记压缩、损坏文件隔离降级、原子写不留 tmp。
 */
class PromptTemplateStoreTest {

    @TempDir
    Path tempDir;

    private PromptTemplateStore newStore() {
        return new PromptTemplateStore(tempDir.resolve("prompt-templates.json"));
    }

    // ==================== 往返 ====================

    @Test
    void missingFileLoadsEmpty() {
        assertTrue(newStore().load().isEmpty());
    }

    @Test
    void saveAndLoadRoundtrip() throws Exception {
        PromptTemplateStore store = newStore();
        List<StoredTemplate> in = List.of(
                new StoredTemplate("my-tpl", "📌", "我的模板", "一句话说明", "正文提示词", false),
                new StoredTemplate("code-review", null, null, null, null, true));
        store.save(in);
        List<StoredTemplate> out = store.load();
        assertEquals(2, out.size());
        assertEquals("my-tpl", out.get(0).id());
        assertEquals("我的模板", out.get(0).title());
        assertTrue(out.get(1).hidden());
    }

    @Test
    void saveLeavesNoTmpBehindAndOverwritesAtomically() throws Exception {        PromptTemplateStore store = newStore();
        store.save(List.of(new StoredTemplate("a", "", "旧标题", "", "旧正文", false)));
        store.save(List.of(new StoredTemplate("b", "", "新标题", "", "新正文", false)));
        assertFalse(Files.exists(tempDir.resolve("prompt-templates.json.tmp")));
        assertEquals(List.of("b"), store.load().stream().map(StoredTemplate::id).toList());
    }

    // ==================== normalize 正向 ====================

    @Test
    void normalizeTrimsAndCompressesHiddenMarkers() {
        PromptTemplateStore store = newStore();
        List<StoredTemplate> out = store.normalize(List.of(
                new StoredTemplate("  my-tpl  ", " 📌 ", " 标题 ", " 说明 ", " 正文 ", false),
                new StoredTemplate("code-review", "残留icon", "残留title", "残留desc", "残留prompt", true)));
        assertEquals(2, out.size());
        StoredTemplate full = out.get(0);
        assertEquals("my-tpl", full.id());
        assertEquals("📌", full.icon());
        assertEquals("标题", full.title());
        assertEquals("正文", full.prompt());
        // 隐藏标记只保留 id，其余字段清空
        StoredTemplate hidden = out.get(1);
        assertEquals("code-review", hidden.id());
        assertTrue(hidden.hidden());
        assertNull(hidden.title());
        assertNull(hidden.prompt());
    }

    @Test
    void normalizeAcceptsEmptyAndNull() {
        assertTrue(newStore().normalize(null).isEmpty());
        assertTrue(newStore().normalize(List.of()).isEmpty());
    }

    // ==================== normalize 反向 ====================

    @Test
    void normalizeRejectsBlankId() {
        PromptTemplateStore store = newStore();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> store.normalize(List.of(new StoredTemplate("  ", "", "标题", "", "正文", false))));
        assertTrue(e.getMessage().contains("id 不能为空"));
    }

    @Test
    void normalizeRejectsDuplicateId() {
        PromptTemplateStore store = newStore();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> store.normalize(List.of(
                        new StoredTemplate("dup", "", "标题一", "", "正文一", false),
                        new StoredTemplate("dup", "", "标题二", "", "正文二", false))));
        assertTrue(e.getMessage().contains("id 重复"));
    }

    @Test
    void normalizeRejectsFullEntryWithoutTitleOrPrompt() {
        PromptTemplateStore store = newStore();
        assertTrue(assertThrows(IllegalArgumentException.class, () -> store.normalize(List.of(
                new StoredTemplate("a", "", "  ", "", "正文", false)))).getMessage().contains("标题不能为空"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> store.normalize(List.of(
                new StoredTemplate("a", "", "标题", "", "  ", false)))).getMessage().contains("提示词不能为空"));
    }

    @Test
    void normalizeRejectsOverlengthFields() {
        PromptTemplateStore store = newStore();
        assertTrue(assertThrows(IllegalArgumentException.class, () -> store.normalize(List.of(
                new StoredTemplate("a", "x".repeat(PromptTemplateStore.MAX_ICON_CHARS + 1), "标题", "", "正文", false))))
                .getMessage().contains("icon 超长"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> store.normalize(List.of(
                new StoredTemplate("a", "", "字".repeat(PromptTemplateStore.MAX_TITLE_CHARS + 1), "", "正文", false))))
                .getMessage().contains("title 超长"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> store.normalize(List.of(
                new StoredTemplate("a", "", "标题", "字".repeat(PromptTemplateStore.MAX_DESC_CHARS + 1), "正文", false))))
                .getMessage().contains("desc 超长"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> store.normalize(List.of(
                new StoredTemplate("a", "", "标题", "", "字".repeat(PromptTemplateStore.MAX_PROMPT_CHARS + 1), false))))
                .getMessage().contains("prompt 超长"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> store.normalize(List.of(
                new StoredTemplate("字".repeat(PromptTemplateStore.MAX_ID_CHARS + 1), "", "标题", "", "正文", false))))
                .getMessage().contains("id 超长"));
    }

    @Test
    void normalizeRejectsTooManyEntries() {
        PromptTemplateStore store = newStore();
        List<StoredTemplate> tooMany = java.util.stream.IntStream.range(0, PromptTemplateStore.MAX_COUNT + 1)
                .mapToObj(i -> new StoredTemplate("t-" + i, "", "标题", "", "正文", false))
                .toList();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> store.normalize(tooMany));
        assertTrue(e.getMessage().contains("条数过多"));
    }

    // ==================== 损坏降级 ====================

    @Test
    void corruptFileQuarantinedAndLoadsEmpty() throws Exception {
        PromptTemplateStore store = newStore();
        Files.writeString(tempDir.resolve("prompt-templates.json"), "{not valid json", StandardCharsets.UTF_8);
        assertTrue(store.load().isEmpty());
        // 损坏文件被改名备份而非覆盖，留有现场
        try (var files = Files.list(tempDir)) {
            assertTrue(files.anyMatch(p -> p.getFileName().toString().startsWith("prompt-templates.json.corrupt-")));
        }
    }
}
