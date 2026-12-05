package top.dddpeter.himate.skills;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SkillInstaller 单测：zip/md 安装、包装目录定位、名称兜底、覆盖语义与路径穿越防护。
 */
class SkillInstallerTest {

    @TempDir
    Path tempDir;

    private SkillInstaller installer() {
        return new SkillInstaller(tempDir.resolve("installed").toString());
    }

    private static MockMultipartFile zipOf(String name, Map<String, String> entries) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return new MockMultipartFile("file", name, "application/zip", bos.toByteArray());
    }

    private static MockMultipartFile mdOf(String name, String content) {
        return new MockMultipartFile("file", name, "text/markdown",
                content.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void 安装带包装目录的技能包() throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("repo-main/pdf-tool/SKILL.md", "---\nname: pdf-tool\ndescription: 处理 PDF\n---\n正文");
        entries.put("repo-main/pdf-tool/references/api.md", "# API");

        SkillInstaller.Installed installed = installer().install(zipOf("pdf-tool.zip", entries), false);

        assertEquals("pdf-tool", installed.name());
        assertFalse(installed.overwritten());
        assertTrue(installed.files().contains("SKILL.md"));
        assertTrue(installed.files().contains("references/api.md"));
        Path dir = Path.of(installed.dir());
        assertTrue(Files.isRegularFile(dir.resolve("SKILL.md")));
        assertTrue(Files.isRegularFile(dir.resolve("references/api.md")));
        assertEquals("# API", Files.readString(dir.resolve("references/api.md")));
    }

    @Test
    void 包根SKILL_md时用包名兜底() throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("SKILL.md", "无 frontmatter 的技能正文");
        SkillInstaller.Installed installed = installer().install(zipOf("my-skill.zip", entries), false);

        assertEquals("my-skill", installed.name());
        assertTrue(Path.of(installed.dir()).endsWith("my-skill"));
    }

    @Test
    void 安装单个SKILL_md文件() throws IOException {
        SkillInstaller.Installed installed = installer().install(
                mdOf("upload.md", "---\nname: solo\ndescription: d\n---\n正文"), false);

        assertEquals("solo", installed.name());
        assertEquals("d", SkillRegistry.parseFrontmatter(Path.of(installed.dir()).resolve("SKILL.md")).get("description"));
        assertTrue(Files.readString(Path.of(installed.dir()).resolve("SKILL.md")).contains("正文"));
    }

    @Test
    void 同名技能冲突需显式覆盖() throws IOException {
        SkillInstaller installer = installer();
        installer.install(mdOf("a.md", "---\nname: dup\n---\n第一版"), false);

        assertThrows(IllegalStateException.class,
                () -> installer.install(mdOf("a.md", "---\nname: dup\n---\n第二版"), false));
        assertTrue(Files.readString(Path.of(installer.installRoot().toString(), "dup", "SKILL.md")).contains("第一版"),
                "未覆盖时保留旧内容");

        SkillInstaller.Installed overwritten = installer.install(
                mdOf("a.md", "---\nname: dup\n---\n第二版"), true);
        assertTrue(overwritten.overwritten());
        assertTrue(Files.readString(Path.of(overwritten.dir(), "SKILL.md")).contains("第二版"));
    }

    @Test
    void 拒绝路径穿越条目() throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        entries.put("../evil.md", "x");
        entries.put("skill/SKILL.md", "---\nname: x\n---\n正文");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> installer().install(zipOf("evil.zip", entries), true));
        assertTrue(e.getMessage().contains("非法路径"));
    }

    @Test
    void 未找到或存在多个SKILL_md时报错() throws IOException {
        Map<String, String> empty = Map.of("readme.md", "x");
        assertThrows(IllegalArgumentException.class,
                () -> installer().install(zipOf("empty.zip", empty), true));

        Map<String, String> two = new LinkedHashMap<>();
        two.put("a/SKILL.md", "---\nname: a\n---\nA");
        two.put("b/SKILL.md", "---\nname: b\n---\nB");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> installer().install(zipOf("two.zip", two), true));
        assertTrue(e.getMessage().contains("多个 SKILL.md"));
    }

    @Test
    void 拒绝不支持的文件类型与空文件() {
        assertThrows(IllegalArgumentException.class,
                () -> installer().install(mdOf("a.txt", "x"), true));
        assertThrows(IllegalArgumentException.class,
                () -> installer().install(new MockMultipartFile("file", "a.zip", "application/zip", new byte[0]), true));
    }

    @Test
    void 非法frontmatter名称回退到文件名() throws IOException {
        SkillInstaller.Installed installed = installer().install(
                mdOf("../weird name.md", "---\nname: bad name!\n---\n正文"), false);
        assertTrue(SkillInstaller.isValidName(installed.name()));
        assertEquals("weird-name", installed.name());
    }
}