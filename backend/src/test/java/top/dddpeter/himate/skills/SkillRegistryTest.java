package top.dddpeter.himate.skills;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    // ==================== R4：启停与重扫 ====================

    @Test
    void 禁用后从清单与正文中剔除() throws IOException {
        Path root = tempDir.resolve("agents");
        writeSkill(root, "pdf", "---\nname: pdf\ndescription: 处理 PDF\n---\n正文");
        writeSkill(root, "commit", "---\nname: commit\ndescription: 提交代码\n---\n正文");
        SkillRegistry registry = new SkillRegistry(envOf(root.toString()));

        assertFalse(registry.setEnabled("pdf", false), "返回变更后的启用状态");
        assertFalse(registry.isEnabled("pdf"));
        assertEquals(2, registry.list().size(), "禁用不删除技能，仅过滤生效范围");
        assertEquals(List.of("commit"), registry.active().stream().map(Skill::name).toList());
        assertFalse(registry.promptSection().contains("- pdf"));
        assertTrue(registry.promptSection().contains("- commit"));
        assertNull(registry.loadBody("pdf"), "禁用技能的正文不可加载");
        assertNotNull(registry.loadBody("commit"));

        assertTrue(registry.setEnabled("pdf", true), "重新开启返回当前启用状态");
        assertTrue(registry.promptSection().contains("- pdf"));
    }

    @Test
    void 启停不存在的技能报错() {
        SkillRegistry registry = new SkillRegistry(envOf(tempDir.resolve("none").toString()));
        assertThrows(IllegalArgumentException.class, () -> registry.setEnabled("ghost", false));
    }

    @Test
    void describe包含启用状态与来源() throws IOException {
        Path root = tempDir.resolve("agents");
        writeSkill(root, "pdf", "---\nname: pdf\ndescription: 处理 PDF\n---\n正文");
        SkillRegistry registry = new SkillRegistry(envOf(root.toString()));
        registry.setEnabled("pdf", false);

        List<java.util.Map<String, Object>> view = registry.describe();
        assertEquals(1, view.size());
        assertEquals("pdf", view.get(0).get("name"));
        assertEquals(false, view.get(0).get("enabled"));
        assertTrue(String.valueOf(view.get(0).get("source")).contains("agents"));
    }

    @Test
    void 重扫能发现新增技能并清理已消失技能的禁用项() throws IOException {
        Path root = tempDir.resolve("agents");
        writeSkill(root, "pdf", "---\nname: pdf\ndescription: d\n---\n正文");
        SkillRegistry registry = new SkillRegistry(envOf(root.toString()));
        registry.setEnabled("pdf", false);

        writeSkill(root, "ppt", "---\nname: ppt\ndescription: d\n---\n正文");
        registry.rescan();
        assertEquals(List.of("pdf", "ppt"), registry.list().stream().map(Skill::name).toList());
        assertFalse(registry.isEnabled("pdf"), "禁用项在重扫后保留");
        assertTrue(registry.isEnabled("ppt"), "新增技能默认启用");

        // 目录删掉 pdf 后重扫：禁用名单里残留的 pdf 应被清理
        Files.delete(root.resolve("pdf/SKILL.md"));
        Files.delete(root.resolve("pdf"));
        registry.rescan();
        assertEquals(List.of("ppt"), registry.list().stream().map(Skill::name).toList());
        assertTrue(registry.disabled().isEmpty(), "已消失技能的禁用项被清理");
    }

    @Test
    void 禁用名单可从配置加载并持久化() throws IOException {
        Path root = tempDir.resolve("agents");
        writeSkill(root, "pdf", "---\nname: pdf\ndescription: d\n---\n正文");
        writeSkill(root, "commit", "---\nname: commit\ndescription: d\n---\n正文");

        java.util.Map<String, String> kv = new java.util.HashMap<>();
        kv.put(SkillRegistry.DISABLED_KEY, "[\"pdf\",\"ghost\"]"); // ghost 已不存在，应被忽略
        SkillRegistry registry = new SkillRegistry(envOf(root.toString()), fakeStore(kv), new com.fasterxml.jackson.databind.ObjectMapper());

        assertEquals(java.util.Set.of("pdf"), registry.disabled(), "只加载仍存在的技能名");
        assertEquals(List.of("commit"), registry.active().stream().map(Skill::name).toList());

        registry.setEnabled("pdf", true);
        assertEquals("[]", kv.get(SkillRegistry.DISABLED_KEY), "启用后写回落库");
        assertEquals(2, registry.active().size());
    }

    /** 用内存 Map 模拟 app_config 行为（不碰真实 SQLite）。 */
    private static top.dddpeter.himate.db.SessionMetaStore fakeStore(java.util.Map<String, String> kv) {
        return new top.dddpeter.himate.db.SessionMetaStore(null) {
            @Override
            public String getConfig(String key) {
                return kv.get(key);
            }

            @Override
            public void putConfig(String key, String value) {
                kv.put(key, value);
            }
        };
    }
}
