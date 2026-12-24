package top.dddpeter.himate.tools;

import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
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
                // 活动内容（html/svg/xml）不进 /files/** 存储根，见 ACTIVE_CONTENT_EXTENSIONS
                if (raw.matches("[a-z0-9]{1,10}") && !ACTIVE_CONTENT_EXTENSIONS.contains(raw)) {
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
     * 落盘名 = {@code {unix_ts}_{清洗后主体}.{extension}}，同名自动加 {@code -2}/{@code -3}。
     *
     * <p>原名清洗（防路径穿越与注入）：只取最后一段（{@code /}、{@code \} 分割）、
     * 剥掉控制字符与 {@code <>:"/\|?*}、去首尾空白与首尾点号、长度截断 180、保留中文；
     * 清洗后为空则主体回落 {@code upload}。
     *
     * <p>扩展名口径：<b>以传入的 {@code extension} 为准</b>（由 MIME 嗅探得出），
     * 原名自带的扩展名被<b>替换</b>而非叠加——伪装成 {@code .jpg} 的 PDF 落成
     * {@code .pdf}，不产生 {@code photo.jpg.pdf} 这种双扩展名。
     *
     * @param data         文件内容
     * @param extension    扩展名（不含点或含点均可；非法则回落 {@code bin}）
     * @param originalName 原始文件名（可为空；含路径时只取最后一段）
     * @return 存储根目录下的相对文件名
     * @throws IOException 同名变体用尽（超过 99）时抛出
     */
    public String storeWithName(byte[] data, String extension, String originalName) throws IOException {
        String ext = sanitizeExtension(extension);
        String base = sanitizeBaseName(originalName);
        long stamp = System.currentTimeMillis() / 1000L;
        Set<String> taken = takenDisplayNames();
        for (int i = 1; i <= 99; i++) {
            String variant = i == 1 ? base : base + "-" + i;
            String key = variant + "." + ext;
            if (taken.contains(key)) {
                // 展示名已被占用（跨秒同名也算）→ 换下一个变体
                continue;
            }
            String filename = stamp + "_" + variant + "." + ext;
            try {
                Files.write(root().resolve(filename), data,
                        StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                return filename;
            } catch (FileAlreadyExistsException e) {
                // 同秒并发写入撞名：记下并换下一个变体
                taken.add(key);
            }
        }
        throw new IOException("同名附件过多（" + base + "…-99 已用尽），无法生成唯一文件名");
    }

    /**
     * 存储根下由本方法落盘的文件展示名（去掉 {@code {unix_ts}_} 前缀，含扩展名）。
     *
     * <p>判重按「展示名」而非完整路径：时间戳只精确到秒，跨秒同名附件若都叫
     * {@code 报告.pdf}，用户看到的是两个同名文件，分不清谁是谁。
     */
    private Set<String> takenDisplayNames() throws IOException {
        Set<String> taken = new HashSet<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(root())) {
            for (Path p : stream) {
                String name = p.getFileName().toString();
                // 只认本方法自己的命名（{unix_ts}_{主体}.{扩展名}），不与既有 UUID 命名互相干扰
                int us = name.indexOf('_');
                if (us > 0 && name.substring(0, us).chars().allMatch(Character::isDigit)) {
                    // 用 substring 去掉前缀（不用 replaceFirst：展示名里的 $ 会被当成组引用）
                    taken.add(name.substring(us + 1));
                }
            }
        } catch (NoSuchFileException e) {
            // 存储根被外部删除：视作无同名文件
            return taken;
        }
        return taken;
    }

    /** 扩展名规范化：字母数字串（1~10 位），非法则回落 bin（防注入，与既有 store 同口径）。 */
    /**
     * 不允许落盘为原扩展名的活动内容（2026-12-23 审计 P1）：{@code /files/**} 免鉴权直出，
     * {@code html/htm/svg/xml} 一旦保留扩展名即成为同源执行面（可读走 localStorage 里的 JWT）。
     * 落盘时统一降级为 {@code bin}——内容解析不受影响（解析走字节与 MIME 嗅探，不看扩展名）。
     */
    private static final Set<String> ACTIVE_CONTENT_EXTENSIONS = Set.of("html", "htm", "svg", "xml");

    private static String sanitizeExtension(String extension) {
        if (extension == null) {
            return "bin";
        }
        String raw = extension.trim().toLowerCase();
        if (raw.startsWith(".")) {
            raw = raw.substring(1);
        }
        if (!raw.matches("[a-z0-9]{1,10}")) {
            return "bin";
        }
        return ACTIVE_CONTENT_EXTENSIONS.contains(raw) ? "bin" : raw;
    }

    /** 原名清洗：取最后一段 → 剥控制字符与 Windows 非法字符 → trim → 去原扩展名 → 截断 180。 */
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
        // 去掉原扩展名：最终扩展名一律以传入的 extension 为准（替换而非叠加）
        int dot = name.lastIndexOf('.');
        if (dot > 0 && name.substring(dot + 1).matches("[A-Za-z0-9]+")) {
            name = name.substring(0, dot);
        }
        name = trimEdges(name);
        if (name.isEmpty()) {
            return "upload";
        }
        return truncate(name);
    }

    /**
     * 长度截断 180：字符数与 UTF-8 字节数双口径。
     *
     * <p>字节口径是必须的——Linux ext4 单个文件名上限 255 字节，180 个中文字符占 540 字节，
     * 只按字符截断会直接落盘失败。
     */
    private static String truncate(String name) {
        String cut = name.length() > 180 ? name.substring(0, 180) : name;
        int bytes = 0;
        int chars = 0;
        while (chars < cut.length()) {
            int cp = cut.codePointAt(chars);
            int size = utf8Length(cp);
            if (bytes + size > 180) {
                break;
            }
            bytes += size;
            chars += Character.charCount(cp);
        }
        return cut.substring(0, chars);
    }

    /** 单个码点的 UTF-8 字节数（不分配临时字符串）。 */
    private static int utf8Length(int cp) {
        if (cp < 0x80) {
            return 1;
        }
        if (cp < 0x800) {
            return 2;
        }
        if (cp < 0x10000) {
            return 3;
        }
        return 4;
    }

    /** 去掉首尾的空白与点号（防 ".." 之类的残留与隐藏文件怪名）。 */
    private static String trimEdges(String name) {
        int start = 0;
        int end = name.length();
        while (start < end && (name.charAt(start) == '.' || name.charAt(start) == ' ')) {
            start++;
        }
        while (end > start && (name.charAt(end - 1) == '.' || name.charAt(end - 1) == ' ')) {
            end--;
        }
        return name.substring(start, end);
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
