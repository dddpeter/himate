package top.dddpeter.himate.project;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.dddpeter.himate.db.ProjectStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ProjectDocsReader 单测：候选文件读取与顺序、缺失降级、超大/非 UTF-8 跳过、内容去重、
 * 单文件截断、会话→项目→主目录解析路径。
 */
class ProjectDocsReaderTest {

    @TempDir
    Path dir;

    private final ProjectStore store = mock(ProjectStore.class);
    private final ProjectDocsReader reader = new ProjectDocsReader(store);

    @Test
    void readsAgentDocsBeforeReadme() throws Exception {
        Files.writeString(dir.resolve("README.md"), "# 说明文档");
        Files.writeString(dir.resolve("AGENTS.md"), "项目约定：Maven 构建");
        String section = reader.sectionFor(dir);
        assertTrue(section.contains("【项目上下文】"));
        assertTrue(section.contains("项目约定：Maven 构建"));
        assertTrue(section.contains("# 说明文档"));
        // agent 行为约定在前、通用说明在后
        assertTrue(section.indexOf("AGENTS.md") < section.indexOf("README.md"));
    }

    @Test
    void emptyWhenNoCandidates() {
        assertEquals("", reader.sectionFor(dir));
    }

    @Test
    void emptyWhenDirMissingOrNull() {
        assertEquals("", reader.sectionFor(dir.resolve("nope")));
        assertEquals("", reader.sectionFor((Path) null));
    }

    @Test
    void readsSubdirCopilotInstructions() throws Exception {
        Files.createDirectories(dir.resolve(".github"));
        Files.writeString(dir.resolve(".github/copilot-instructions.md"), "Copilot 规则");
        String section = reader.sectionFor(dir);
        assertTrue(section.contains(".github/copilot-instructions.md"));
        assertTrue(section.contains("Copilot 规则"));
    }

    // ==================== 项目记忆段（.agents/*.md 多文件聚合） ====================

    @Test
    void injectsProjectMemoryAggregatedAcrossFiles() throws Exception {
        Files.createDirectories(dir.resolve(".agents"));
        Files.writeString(dir.resolve(".agents/MEMORY.md"), "- 默认记忆条目");
        Files.writeString(dir.resolve(".agents/DECISIONS.md"), "- 用 JDK 21 编译");
        Files.writeString(dir.resolve(".agents/README.md"), "目录说明不是记忆");
        String section = reader.sectionFor(dir);
        assertTrue(section.contains("【项目记忆】"));
        assertTrue(section.contains("- 默认记忆条目"));
        assertTrue(section.contains("- 用 JDK 21 编译"));
        assertFalse(section.contains("目录说明不是记忆"), "README.md 排除在聚合之外");
        // 文件名升序：DECISIONS.md 在 MEMORY.md 之前
        assertTrue(section.indexOf("DECISIONS.md") < section.indexOf("MEMORY.md"));
    }

    @Test
    void capsProjectMemoryAtSixFilesWithRecallHint() throws Exception {
        Files.createDirectories(dir.resolve(".agents"));
        for (int i = 1; i <= 7; i++) {
            Files.writeString(dir.resolve(".agents/T%02d.md".formatted(i)), "- 条目 " + i);
        }
        String section = reader.sectionFor(dir);
        assertTrue(section.contains("T01.md"));
        assertTrue(section.contains("T06.md"));
        assertFalse(section.contains("- 条目 7"), "第 7 个文件不注入正文");
        assertTrue(section.contains("还有 1 个记忆文件未注入"));
        assertTrue(section.contains("recallProjectMemory"));
    }

    @Test
    void noProjectMemoryWithoutAgentsDir() {
        assertFalse(reader.sectionFor(dir).contains("【项目记忆】"));
    }

    @Test
    void dedupesIdenticalContent() throws Exception {
        // 软链/复制场景：CLAUDE.md 内容与 AGENTS.md 相同时只注入一次
        Files.writeString(dir.resolve("AGENTS.md"), "同一份约定");
        Files.writeString(dir.resolve("CLAUDE.md"), "同一份约定");
        String section = reader.sectionFor(dir);
        assertEquals(1, count(section, "同一份约定"));
        assertFalse(section.contains("--- CLAUDE.md ---"));
    }

    @Test
    void truncatesLongFile() throws Exception {
        String longText = "长".repeat(ProjectDocsReader.MAX_FILE_CHARS + 100);
        Files.writeString(dir.resolve("README.md"), longText);
        String section = reader.sectionFor(dir);
        assertTrue(section.contains("中段省略"));
        assertFalse(section.contains(longText));
    }

    @Test
    void 长文档截断保留头部与尾部指针区() {
        // AGENTS.md 实况：约定正文在前、教训指针行追加在尾部——纯头部截断会让指针永远不可见
        String tail = "\n- 教训: docs/lessons/2026-12-xxx.md（含踩坑与正确做法，按需读取）";
        String raw = "A".repeat(12000 - tail.length()) + tail;
        String clamped = ProjectDocsReader.clampForTest(raw, 8000);
        // 头部约定正文保留（前 6000 字符原样）
        assertEquals("A".repeat(6000), clamped.substring(0, 6000));
        // 尾部指针行保留（教训可达性的生命线），且按整行边界对齐不腰斩
        assertTrue(clamped.endsWith("按需读取）"),
                "截断必须保留尾部: " + clamped.substring(clamped.length() - 80));
        // 总长不超限（省略标记计入预算）
        assertTrue(clamped.length() <= 8000 + 40);
        // 短文档原样返回
        assertEquals("短内容", ProjectDocsReader.clampForTest("短内容", 8000));
    }

    @Test
    void skipsOversizedFileButKeepsOthers() throws Exception {
        Files.write(dir.resolve("GEMINI.md"), new byte[(int) ProjectDocsReader.MAX_FILE_BYTES + 1]);
        Files.writeString(dir.resolve("README.md"), "# readme");
        String section = reader.sectionFor(dir);
        assertFalse(section.contains("GEMINI.md"));
        assertTrue(section.contains("# readme"));
    }

    @Test
    void skipsNonUtf8File() throws Exception {
        // 「中文」的 GBK 编码字节，按 UTF-8 解码抛 MalformedInputException → 整个文件跳过不阻断
        Files.write(dir.resolve("README.md"), new byte[]{(byte) 0xD6, (byte) 0xD0, (byte) 0xCE, (byte) 0xC4});
        assertEquals("", reader.sectionFor(dir));
    }

    @Test
    void sessionWithoutProjectOrDirInjectsNothing() {
        when(store.projectOfSession("s1")).thenReturn(null);
        assertEquals("", reader.sectionFor("s1"));

        // 纯分组项目（无目录）同样不注入
        when(store.projectOfSession("s2")).thenReturn(new ProjectStore.Project(
                "p1", "纯分组", List.of(), Map.of(), 1L, 1L));
        assertEquals("", reader.sectionFor("s2"));
    }

    @Test
    void sessionProjectPrimaryDirIsRead() throws Exception {
        Files.writeString(dir.resolve("AGENTS.md"), "来自主目录");
        when(store.projectOfSession("s3")).thenReturn(new ProjectStore.Project(
                "p2", "项目", List.of(dir.toString()), Map.of(), 1L, 1L));
        when(store.isTrusted("p2")).thenReturn(true);
        String section = reader.sectionFor("s3");
        assertTrue(section.contains("来自主目录"));
    }

    // ==================== 信任门（ROADMAP 项 4） ====================

    @Test
    void untrustedSessionSkipsConventionMemoryButKeepsReadmeDowngraded() throws Exception {
        Files.writeString(dir.resolve("AGENTS.md"), "项目约定：必须 Maven 构建");
        Files.writeString(dir.resolve("README.md"), "# 说明文档");
        Files.createDirectories(dir.resolve(".agents"));
        Files.writeString(dir.resolve(".agents/MEMORY.md"), "# 项目记忆\n- 敏感记忆条目");
        when(store.projectOfSession("s-ux")).thenReturn(new ProjectStore.Project(
                "pu", "陌生仓库", List.of(dir.toString()), Map.of(), 1L, 1L));
        when(store.isTrusted("pu")).thenReturn(false);

        String section = reader.sectionFor("s-ux");
        assertTrue(section.contains("未注入（仓库未受信任）"), "段首提示行必须出现: " + section);
        assertTrue(section.contains("README.md"), "README 始终注入");
        assertTrue(section.contains("仅作参考资料"), "README 降权措辞");
        assertFalse(section.contains("项目约定：必须 Maven 构建"), "AGENTS.md 不得注入");
        assertFalse(section.contains("敏感记忆条目"), "项目记忆不得注入");
    }

    @Test
    void trustedSessionInjectsAsBefore() throws Exception {
        Files.writeString(dir.resolve("AGENTS.md"), "项目约定：必须 Maven 构建");
        when(store.projectOfSession("s-tx")).thenReturn(new ProjectStore.Project(
                "pt", "信任仓库", List.of(dir.toString()), Map.of(), 1L, 1L));
        when(store.isTrusted("pt")).thenReturn(true);
        assertTrue(reader.sectionFor("s-tx").contains("项目约定：必须 Maven 构建"));
    }

    @Test
    void nullSessionInjectsNothing() {
        assertEquals("", reader.sectionFor((String) null));
    }

    @Test
    void 教训段落注入最近五条且空文件跳过() throws Exception {
        Files.createDirectories(dir.resolve("docs/lessons"));
        Files.writeString(dir.resolve("docs/lessons/2026-12-a.md"), "教训A正文");
        Files.writeString(dir.resolve("docs/lessons/2026-12-b.md"), "教训B正文");
        Files.writeString(dir.resolve("docs/lessons/2026-12-c.md"), "");  // 空文件跳过
        String section = reader.sectionFor(dir);
        // 教训段在最前、带确切段落头
        assertTrue(section.startsWith("## 已确认教训（近 5 条，遵守避免重蹈）"),
                "教训段应在最前: " + section.substring(0, Math.min(120, section.length())));
        assertTrue(section.contains("教训A正文"));
        assertTrue(section.contains("教训B正文"));
        // 无 AGENTS.md 时其后不出现空的项目约定段
        assertFalse(section.contains("【项目上下文】"));
    }

    @Test
    void 无教训目录不产生空段() {
        assertEquals("", reader.sectionFor(dir));
    }

    private static int count(String s, String needle) {
        int n = 0;
        int idx = 0;
        while ((idx = s.indexOf(needle, idx)) >= 0) {
            n++;
            idx += needle.length();
        }
        return n;
    }
}
