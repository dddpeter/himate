package top.dddpeter.himate.skills;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 技能上传安装：接受 {@code .zip}（标准技能目录打包）或单个 {@code SKILL.md}。
 *
 * <p>安装目标是 {@code ~/.himate/skills/<技能名>}（{@code skills.install-dir} 可覆盖），
 * 与 {@link SkillRegistry} 默认扫描目录一致，装完 {@link SkillRegistry#rescan()} 即可用。
 *
 * <p><b>安全边界</b>：zip 条目路径归一化后必须落在解压临时目录内（拒绝绝对路径与 {@code ..}）；
 * 解压总量 64MB / 单条 8MB / 条目数 1000 / 上传包 20MB 上限；技能目录名只允许
 * {@code [A-Za-z0-9._-]}，因此安装路径不会逃出 install-root。仅读取文本，不执行包内脚本。
 */
@Service
public class SkillInstaller {

    private static final Logger log = LoggerFactory.getLogger(SkillInstaller.class);

    private static final long MAX_UPLOAD_BYTES = 20L * 1024 * 1024;
    private static final long MAX_TOTAL_UNCOMPRESSED = 64L * 1024 * 1024;
    private static final long MAX_ENTRY_BYTES = 8L * 1024 * 1024;
    private static final int MAX_ENTRIES = 1000;
    private static final int MAX_SKILL_MD_BYTES = 512 * 1024;
    private static final int MAX_REPORTED_FILES = 50;

    private final Path installRoot;

    public SkillInstaller(@Value("${skills.install-dir:}") String configuredDir) {
        this.installRoot = (configuredDir == null || configuredDir.isBlank())
                ? Path.of(System.getProperty("user.home"), ".himate", "skills")
                : Path.of(configuredDir.trim());
    }

    /** 安装结果（files 为相对技能目录的路径，最多 50 条）。 */
    public record Installed(String name, String dir, List<String> files, boolean overwritten) {
    }

    /**
     * 安装技能。
     *
     * @param file      上传的 .zip 或 .md 文件
     * @param overwrite 同名技能已存在时是否覆盖
     * @throws IllegalArgumentException 文件类型/内容/大小/名称不合法
     * @throws IllegalStateException    同名技能已存在或落盘失败
     */
    public Installed install(MultipartFile file, boolean overwrite) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("上传文件为空");
        }
        if (file.getSize() > MAX_UPLOAD_BYTES) {
            throw new IllegalArgumentException("上传包超过 20MB 上限");
        }
        String original = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        String lower = original.toLowerCase();
        boolean zip = lower.endsWith(".zip");
        boolean single = lower.endsWith(".md") || lower.endsWith(".markdown");
        if (!zip && !single) {
            throw new IllegalArgumentException("仅支持 .zip 技能包或单个 .md（SKILL.md）文件");
        }

        Files.createDirectories(installRoot);
        Path staging = Files.createTempDirectory(installRoot, ".install-");
        try {
            String fallbackName = stripExtension(original);
            Path skillRoot;
            if (zip) {
                extractZip(file, staging);
                skillRoot = locateSkillRoot(staging);
            } else {
                skillRoot = staging.resolve("upload");
                Files.createDirectories(skillRoot);
                Path target = skillRoot.resolve("SKILL.md");
                try (InputStream in = file.getInputStream()) {
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }

            Path skillMd = skillRoot.resolve("SKILL.md");
            validateSkillMd(skillMd);
            String name = resolveName(skillMd, fallbackName);
            Path targetDir = installRoot.resolve(name).toAbsolutePath().normalize();
            Path normalizedRoot = installRoot.toAbsolutePath().normalize();
            if (!targetDir.startsWith(normalizedRoot) || targetDir.equals(normalizedRoot)) {
                throw new IllegalArgumentException("非法的技能名称：" + name);
            }
            boolean existed = Files.exists(targetDir);
            if (existed && !overwrite) {
                throw new IllegalStateException("技能「" + name + "」已存在，勾选「覆盖同名技能」后重试");
            }
            replaceDirectory(skillRoot, targetDir);
            List<String> files = listFiles(targetDir);
            log.info("技能安装成功: {} → {}（{} 个文件，覆盖={}）", original, targetDir, files.size(), existed);
            return new Installed(name, targetDir.toString(), files, existed);
        } finally {
            deleteTree(staging);
        }
    }

    /** 安装根目录（供管理界面提示）。 */
    public Path installRoot() {
        return installRoot;
    }

    // ==================== zip 解压 ====================

    private void extractZip(MultipartFile file, Path staging) throws IOException {
        long total = 0;
        int count = 0;
        Path root = staging.toAbsolutePath().normalize();
        try (ZipInputStream zip = new ZipInputStream(file.getInputStream())) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) {
                    continue;
                }
                count++;
                if (count > MAX_ENTRIES) {
                    throw new IllegalArgumentException("技能包条目超过 " + MAX_ENTRIES + " 个上限");
                }
                String entryName = entry.getName().replace('\\', '/');
                Path relative = Path.of(entryName).normalize();
                if (relative.isAbsolute() || relative.startsWith("..") || entryName.contains("../")
                        || entryName.startsWith("/")) {
                    throw new IllegalArgumentException("技能包内含非法路径：" + entry.getName());
                }
                Path target = root.resolve(relative).normalize();
                if (!target.startsWith(root)) {
                    throw new IllegalArgumentException("技能包内含非法路径：" + entry.getName());
                }
                Files.createDirectories(target.getParent());
                long written = copyLimited(zip, target);
                if (written >= MAX_ENTRY_BYTES) {
                    throw new IllegalArgumentException("技能包内单文件超过 8MB 上限：" + entry.getName());
                }
                total += written;
                if (total > MAX_TOTAL_UNCOMPRESSED) {
                    throw new IllegalArgumentException("解压总量超过 64MB 上限");
                }
            }
        }
        if (count == 0) {
            throw new IllegalArgumentException("技能包为空");
        }
    }

    /** 逐块写入并返回字节数；达到单条上限即停止（由调用方判定为超限）。 */
    private static long copyLimited(InputStream in, Path target) throws IOException {
        byte[] buf = new byte[8192];
        long written = 0;
        try (var out = Files.newOutputStream(target)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                written += n;
                if (written > MAX_ENTRY_BYTES) {
                    break;
                }
                out.write(buf, 0, n);
            }
        }
        return written;
    }

    /**
     * 定位技能根目录：优先包根 SKILL.md，其次唯一的一级包装目录，最后全包唯一 SKILL.md
     * （兼容 GitHub 下载的 {@code repo-main/skill-name/SKILL.md} 结构）。
     */
    private static Path locateSkillRoot(Path staging) throws IOException {
        if (Files.isRegularFile(staging.resolve("SKILL.md"))) {
            return staging;
        }
        List<Path> skillMds;
        try (var stream = Files.walk(staging, 3)) {
            skillMds = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().equalsIgnoreCase("SKILL.md"))
                    .toList();
        }
        if (skillMds.isEmpty()) {
            throw new IllegalArgumentException("技能包内未找到 SKILL.md");
        }
        if (skillMds.size() > 1) {
            throw new IllegalArgumentException("技能包内含多个 SKILL.md，无法确定安装哪一个（请只打包一个技能）");
        }
        return skillMds.get(0).getParent();
    }

    private static void validateSkillMd(Path skillMd) throws IOException {
        if (!Files.isRegularFile(skillMd)) {
            throw new IllegalArgumentException("技能包内未找到 SKILL.md");
        }
        long size = Files.size(skillMd);
        if (size == 0) {
            throw new IllegalArgumentException("SKILL.md 为空");
        }
        if (size > MAX_SKILL_MD_BYTES) {
            throw new IllegalArgumentException("SKILL.md 超过 512KB 上限");
        }
    }

    /** 技能名：frontmatter name（合法时）→ 上传文件名兜底 → 时间戳。 */
    private static String resolveName(Path skillMd, String fallback) throws IOException {
        Map<String, String> meta = SkillRegistry.parseFrontmatter(skillMd);
        String name = meta.getOrDefault("name", "").trim();
        if (isValidName(name)) {
            return name;
        }
        String sanitized = sanitize(fallback);
        return isValidName(sanitized) ? sanitized : "skill-" + System.currentTimeMillis();
    }

    static boolean isValidName(String name) {
        return name != null && name.matches("[A-Za-z0-9._-]{1,64}");
    }

    private static String sanitize(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim().replaceAll("[^A-Za-z0-9._-]", "-").replaceAll("-{2,}", "-");
    }

    private static String stripExtension(String name) {
        if (name == null) {
            return "";
        }
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        String base = slash >= 0 ? name.substring(slash + 1) : name;
        int dot = base.lastIndexOf('.');
        return dot > 0 ? base.substring(0, dot) : base;
    }

    // ==================== 文件工具 ====================

    private static List<String> listFiles(Path root) throws IOException {
        List<String> out = new ArrayList<>();
        try (var stream = Files.walk(root)) {
            stream.filter(Files::isRegularFile)
                    .map(p -> root.relativize(p).toString().replace('\\', '/'))
                    .sorted()
                    .limit(MAX_REPORTED_FILES)
                    .forEach(out::add);
        }
        return out;
    }

    /**
     * 用新内容替换目标目录：先在同级把新目录完整拷新，再换名顶替。
     * 不先删旧的——拷贝中途失败（磁盘满、单文件超限、文件被占用）时旧技能原样还在，
     * 最坏也只是留下一个临时目录。
     */
    private static void replaceDirectory(Path source, Path targetDir) throws IOException {
        Path parent = targetDir.getParent();
        Path fresh = Files.createTempDirectory(parent, ".install-new-");
        Path backup = null;
        boolean done = false;
        try {
            copyTree(source, fresh);
            if (Files.exists(targetDir)) {
                backup = Files.createTempDirectory(parent, ".install-old-");
                Files.delete(backup);
                Files.move(targetDir, backup);
            }
            Files.move(fresh, targetDir);
            done = true;
        } catch (IOException e) {
            if (backup != null && !Files.exists(targetDir)) {
                try {
                    Files.move(backup, targetDir);   // 顶替失败：把旧技能放回去
                } catch (IOException restoreError) {
                    // 不让“恢复失败”掩盖原始错误：带上原始异常一起抛出
                    e.addSuppressed(restoreError);
                }
            }
            throw e;
        } finally {
            deleteTree(fresh);
            // 旧目录已成功让位才清理；放回去也失败时留着，别把用户仅剩的一份删了
            if (backup != null && (done || Files.exists(targetDir))) {
                deleteTree(backup);
            }
        }
    }

    private static void copyTree(Path source, Path target) throws IOException {
        Path normalizedSource = source.toAbsolutePath().normalize();
        Path normalizedTarget = target.toAbsolutePath().normalize();
        try (var stream = Files.walk(normalizedSource)) {
            for (Path path : stream.toList()) {
                Path dest = normalizedTarget.resolve(normalizedSource.relativize(path));
                if (Files.isDirectory(path)) {
                    Files.createDirectories(dest);
                } else {
                    Files.createDirectories(dest.getParent());
                    Files.copy(path, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void deleteTree(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("清理临时文件失败 {}: {}", p, e.getMessage());
                }
            });
        } catch (IOException e) {
            log.warn("清理目录失败 {}: {}", root, e.getMessage());
        }
    }

    /** 读取文本（供单测/排障核对安装内容）。 */
    static String readInstalled(Path skillMd) throws IOException {
        return Files.readString(skillMd, StandardCharsets.UTF_8);
    }
}
