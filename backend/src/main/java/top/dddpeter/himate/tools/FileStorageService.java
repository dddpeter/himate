package top.dddpeter.himate.tools;

import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * 文件存储服务（本地磁盘）。
 *
 * <p>根目录经 {@link StoragePathService} 运行时可变（设置页热切，2026-12-11）——
 * 每次读写现场取 {@code root()}，不缓存 Path 成员。
 */
@Service
public class FileStorageService {

    private final StoragePathService storagePaths;

    public FileStorageService(StoragePathService storagePaths) {
        this.storagePaths = storagePaths;
        try {
            Files.createDirectories(storagePaths.root());
        } catch (IOException e) {
            throw new IllegalStateException("无法创建文件存储目录: " + storagePaths.root(), e);
        }
    }

    /** 当前存储根（每次现场取，支持运行时切换）。 */
    private Path root() {
        return storagePaths.root();
    }

    /**
     * 保存上传文件，返回相对路径。
     * 扩展名规范化：取最后一个 '.' 后的字母数字串（防 ".PDF " 大写/空格/注入字符），
     * 非法扩展名整体丢弃（不影响内容解析，fileType 由 Controller 单独判定）。
     */
    public String store(MultipartFile file) throws IOException {
        String original = file.getOriginalFilename();
        String ext = "";
        if (original != null) {
            int dot = original.lastIndexOf('.');
            if (dot >= 0 && dot < original.length() - 1) {
                String raw = original.substring(dot + 1).toLowerCase();
                if (raw.matches("[a-z0-9]{1,10}")) {
                    ext = "." + raw;
                }
            }
        }
        String filename = UUID.randomUUID() + ext;
        Path target = root().resolve(filename);
        Files.copy(file.getInputStream(), target, StandardCopyOption.REPLACE_EXISTING);
        return filename;
    }

    /**
     * 保存字节数据（生成的媒体/文档等），返回相对路径文件名。
     */
    public String store(byte[] data, String extension) throws IOException {
        String ext = extension.startsWith(".") ? extension : "." + extension;
        String filename = UUID.randomUUID() + ext;
        Files.write(root().resolve(filename), data);
        return filename;
    }

    /**
     * 保存字节数据并<b>保留原始文件名</b>（飞书入站附件口径，DESIGN-FEISHU-ATTACHMENTS D3）：
     * 落盘名 = {@code {unix_ts}_{清洗后原名}}，同名自动加 {@code -2}/{@code -3}。
     *
     * <p>文件名清洗：只取最后一段（{@code /}、{@code \} 分割）、剥掉控制字符与
     * {@code <>:"/\|?*}、去首尾空白、长度截断 180、保留中文——杜绝路径穿越与非法字符。
     *
     * <p>扩展名以传入的 {@code extension} 为准（由 MIME 嗅探得出）：与原名自带的扩展名不一致时
     * <b>替换</b>原扩展名（伪装成 {@code .jpg} 的 PDF 落成 {@code .pdf}），不产生双扩展名。
     *
     * @param extension   扩展名（不含点或含点均可）
     * @param originalName 原始文件名（可为空）
     * @return 存储根目录下的相对文件名
     */
    public String storeWithName(byte[] data, String extension, String originalName) throws IOException {
        String ext = sanitizeExtension(extension);
        String base = sanitizeBaseName(originalName);
        long stamp = System.currentTimeMillis() / 1000L;
        // 同名判定按「去掉时间戳前缀后的展示名」算：跨秒同名也加 -2/-3（最多 99），
        // 否则同一秒内的两次同名附件会互相覆盖
        String variant = uniqueVariant(base, ext);
        String filename = stamp + "_" + variant + "." + ext;
        Path target = root().resolve(filename);
        Files.write(target, data);
        return filename;
    }

    /**
     * 同名变体选择：{@code base} → {@code base-2} → …，直到 99；用尽则抛错。
     * 判重口径：存储根下已有文件的「去时间戳前缀 + 去扩展名」展示名。
     */
    private String uniqueVariant(String base, String ext) throws IOException {
        Set<String> taken = new HashSet<>();
        Path root = root();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root)) {
            for (Path p : stream) {
                String name = p.getFileName().toString();
                int dot = name.lastIndexOf('.');
                String stem = dot > 0 ? name.substring(0, dot) : name;
                taken.add(stem.replaceFirst("^\\d+_", ""));
            }
        }
        String variant = base;
        for (int i = 2; taken.contains(variant) && i <= 99; i++) {
            variant = base + "-" + i;
        }
        if (taken.contains(variant)) {
            throw new IOException("同名附件过多（-" + base + "…99 已用尽），无法生成唯一文件名");
        }
        return variant;
    }

    /** 扩展名规范化：字母数字串（1~10 位），非法则回落 bin（防注入，与既有 store 同口径）。 */
    private static String sanitizeExtension(String extension) {
        if (extension == null) {
            return "bin";
        }
        String raw = extension.trim().toLowerCase();
        if (raw.startsWith(".")) {
            raw = raw.substring(1);
        }
        return raw.matches("[a-z0-9]{1,10}") ? raw : "bin";
    }

    /** 原名清洗：取最后一段 → 剥控制字符与 Windows 非法字符 → trim → 截断 180 → 去原扩展名。 */
    private static String sanitizeBaseName(String originalName) {
        if (originalName == null || originalName.isBlank()) {
            return "upload";
        }
        String name = originalName.trim();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7F || "<>:\"/\\|?*".indexOf(c) >= 0) {
                continue;
            }
            sb.append(c);
        }
        name = sb.toString().trim();
        // 去掉原扩展名：扩展名以嗅探结果为准（伪装文件不能靠原名蒙混）
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            String tail = name.substring(dot + 1);
            if (tail.length() <= 10 && tail.matches("[A-Za-z0-9]+")) {
                name = name.substring(0, dot);
            }
        }
        name = name.trim();
        if (name.isEmpty()) {
            return "upload";
        }
        return name.length() > 180 ? name.substring(0, 180) : name;
    }

    /**
     * 返回文件绝对路径。
     */
    public Path resolve(String filename) {
        return root().resolve(filename);
    }

    /**
     * 读取文件全部文本（用于已落盘文件二次解析）。
     */
    public String readText(String filename) throws IOException {
        return Files.readString(resolve(filename));
    }

    public String getRootPath() {
        return root().toAbsolutePath().toString();
    }
}
