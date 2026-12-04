package top.dddpeter.himate.skills;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SkillRegistry 单测：目录扫描、frontmatter 解析、同名去重、正文加载与 prompt 段落。
 */
class SkillRegistryTest {

    @TempDir
    Path tempDir;

    private void writeSkill(Path root, String dirName, String skillMd) throws IOException {
        Path dir = root.resolve(dirName);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"), skillMd);
    }

    @Test
    void 扫描两个目录并解析frontmatter() throws IOException {
        Path rootA = tempDir.resolve("agents");
        Path rootB = tempDir.resolve("himate");
        writeSkill(rootA, "pdf", """
                ---
                name: pdf
                description: 处理 PDF 文档
                ---
                第一步：读取文件。""");
        writeSkill(rootB, "commit", """
                ---
                name: commit
                description: 提交代码
                ---
                按 conventional commit 格式写信息。""");
        SkillRegistry registry = new SkillRegistry(envOf(rootA + "," + rootB));

        assertEquals(2, registry.list().size());
        // 按名称排序：commit < pdf
        assertEquals("commit", registry.list().get(0).name());
        assertEquals("处理 PDF 文档", registry.list().get(1).description());
        assertTrue(registry.loadBody("pdf").contains("第一步：读取文件。"));
        // 正文不应包含 frontmatter
        assertTrue(!registry.loadBody("pdf").contains("description"));
    }

    @Test
    void 无frontmatter时用目录名兜底() throws IOException {
        Path root = tempDir.resolve("agents");
        writeSkill(root, "plain-skill", "纯正文技能指令。");
        SkillRegistry registry = new SkillRegistry(envOf(root.toString()));

        assertEquals(1, registry.list().size());
        assertEquals("plain-skill", registry.list().get(0).name());
        assertEquals("", registry.list().get(0).description());
        assertEquals("纯正文技能指令。", registry.loadBody("plain-skill"));
    }

    @Test
    void 同名技能先到先得() throws IOException {
        Path rootA = tempDir.resolve("agents");
        Path rootB = tempDir.resolve("himate");
        writeSkill(rootA, "dup", "---\nname: dup\ndescription: A\n---\nA 正文");
        writeSkill(rootB, "dup", "---\nname: dup\ndescription: B\n---\nB 正文");
        SkillRegistry registry = new SkillRegistry(envOf(rootA + "," + rootB));

        assertEquals(1, registry.list().size());
        assertEquals("A", registry.list().get(0).description());
        assertEquals("A 正文", registry.loadBody("dup"));
    }

    @Test
    void 无技能时prompt段落为空() throws IOException {
        Path root = tempDir.resolve("empty");
        Files.createDirectories(root);
        SkillRegistry registry = new SkillRegistry(envOf(root.toString()));
        assertEquals("", registry.promptSection());
        assertNull(registry.loadBody("不存在"));
    }

    @Test
    void prompt段落包含清单与loadSkill指引() throws IOException {
        Path root = tempDir.resolve("agents");
        writeSkill(root, "pdf", "---\nname: pdf\ndescription: 处理 PDF\n---\n正文");
        SkillRegistry registry = new SkillRegistry(envOf(root.toString()));

        String section = registry.promptSection();
        assertTrue(section.contains("loadSkill"));
        assertTrue(section.contains("- pdf：处理 PDF"));
    }

    private static org.springframework.core.env.Environment envOf(String dirs) {
        return new org.springframework.mock.env.MockEnvironment()
                .withProperty("skills.dirs", dirs);
    }

    @Test
    void loadBody未命中返回null() throws IOException {
        Path root = tempDir.resolve("agents");
        writeSkill(root, "pdf", "---\nname: pdf\ndescription: d\n---\n正文");
        SkillRegistry registry = new SkillRegistry(envOf(root.toString()));
        assertNull(registry.loadBody("other"));
        assertEquals(List.of("pdf"), registry.list().stream().map(Skill::name).toList());
    }
}
