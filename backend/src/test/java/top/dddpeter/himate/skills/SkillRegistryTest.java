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

    // ==================== 调用流程优化：名称容错与附带文件 ====================

    @Test
    void 名称匹配忽略大小写与空白() throws IOException {
        Path root = tempDir.resolve("agents");
        writeSkill(root, "pdf", """
                ---
                name: PDF-Tool
                description: d
                ---
                正文""");
        SkillRegistry registry = new SkillRegistry(envOf(root.toString()));

        assertNotNull(registry.find(" pdf-tool "));
        assertEquals("PDF-Tool", registry.find("pdf-tool").name());
        assertTrue(registry.isEnabled("pdf-tool"));
        assertEquals("正文", registry.loadBody("PDF-TOOL"));
    }

    @Test
    void 禁用使用规范名不受大小写影响() throws IOException {
        Path root = tempDir.resolve("agents");
        writeSkill(root, "pdf", """
                ---
                name: PDF
                description: d
                ---
                正文""");
        SkillRegistry registry = new SkillRegistry(envOf(root.toString()));

        assertFalse(registry.setEnabled("pdf", false));
        assertFalse(registry.isEnabled("PDF"));
        assertEquals(java.util.Set.of("PDF"), registry.disabled());
    }

    @Test
    void 附带文件可枚举并按需读取() throws IOException {
        Path root = tempDir.resolve("agents");
        writeSkill(root, "pdf", """
                ---
                name: pdf
                description: d
                ---
                正文""");
        Files.createDirectories(root.resolve("pdf/references"));
        Files.writeString(root.resolve("pdf/references/api.md"), "# API\n细节");
        Files.writeString(root.resolve("pdf/logo.png"), "not-really-a-png");
        SkillRegistry registry = new SkillRegistry(envOf(root.toString()));

        List<String> files = registry.resources("pdf");
        assertTrue(files.contains("references/api.md"));
        assertTrue(files.contains("logo.png"));
        assertFalse(files.contains("SKILL.md"));
        assertEquals("# API\n细节", registry.readResource("pdf", "references/api.md"));
        assertThrows(IllegalStateException.class, () -> registry.readResource("pdf", "logo.png"),
                "非文本类型拒绝读取");
        assertThrows(IllegalArgumentException.class, () -> registry.readResource("pdf", "../x.md"),
                "禁止越界");
        assertThrows(IllegalArgumentException.class, () -> registry.readResource("pdf", "/etc/passwd"),
                "禁止绝对路径");
    }

    @Test
    void 禁用的技能不可读附带文件() throws IOException {
        Path root = tempDir.resolve("agents");
        writeSkill(root, "pdf", """
                ---
                name: pdf
                description: d
                ---
                正文""");
        Files.writeString(root.resolve("pdf/notes.md"), "n");
        SkillRegistry registry = new SkillRegistry(envOf(root.toString()));
        registry.setEnabled("pdf", false);

        assertNull(registry.readResource("pdf", "notes.md"));
        assertEquals(List.of(), registry.resources("x"));
    }

    @Test
    void 清单描述超长时截断() throws IOException {
        Path root = tempDir.resolve("agents");
        writeSkill(root, "big", """
                ---
                name: big
                description: %s
                ---
                正文""".formatted("很长的描述".repeat(80)));
        SkillRegistry registry = new SkillRegistry(envOf(root.toString()));
        String section = registry.promptSection();
        assertTrue(section.contains("…"));
        assertTrue(section.length() < 400, "清单不应被超长描述撑大");
        assertTrue(section.contains("readSkillResource"));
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

    @Test
    void 技能目录里的密钥类文件不读进上下文() throws IOException {
        Path root = tempDir.resolve("agents");
        writeSkill(root, "sec", "---\nname: sec\ndescription: d\n---\n正文");
        Files.writeString(root.resolve("sec/.env"), "API_KEY=sk-live");
        Files.writeString(root.resolve("sec/.env.example"), "API_KEY=");
        Files.writeString(root.resolve("sec/prod.env"), "KEY=v");
        Files.writeString(root.resolve("sec/server.key"), "PRIVATE");
        Files.writeString(root.resolve("sec/.env.production"), "API_KEY=sk-live");
        SkillRegistry registry = new SkillRegistry(envOf(root.toString()));

        assertThrows(IllegalStateException.class, () -> registry.readResource("sec", ".env"));
        assertThrows(IllegalStateException.class, () -> registry.readResource("sec", ".env.production"));
        assertThrows(IllegalStateException.class, () -> registry.readResource("sec", "server.key"));
        assertThrows(IllegalStateException.class, () -> registry.readResource("sec", ".env.example"),
                "模板不再按 .env 通行（不在文本白名单），想读示例请改名");
        assertEquals("KEY=v", registry.readResource("sec", "prod.env"), "普通 *.env 配置不受影响");
    }
}
