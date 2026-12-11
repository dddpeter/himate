package top.dddpeter.himate.tools;

import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
