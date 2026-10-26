package com.example.digitalemployee.tools;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/**
 * 文件存储服务（本地磁盘）。
 */
@Service
public class FileStorageService {

    private final Path root;

    public FileStorageService(@Value("${storage.local-path:/data/files}") String rootPath) {
        this.root = Paths.get(rootPath);
        try {
            Files.createDirectories(this.root);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建文件存储目录: " + rootPath, e);
        }
    }

    /**
     * 保存上传文件，返回相对路径。
     */
    public String store(MultipartFile file) throws IOException {
        String original = file.getOriginalFilename();
        String ext = "";
        if (original != null && original.contains(".")) {
            ext = original.substring(original.lastIndexOf('.'));
        }
        String filename = UUID.randomUUID() + ext;
        Path target = root.resolve(filename);
        Files.copy(file.getInputStream(), target, StandardCopyOption.REPLACE_EXISTING);
        return filename;
    }

    /**
     * 保存字节数据（生成的媒体/文档等），返回相对路径文件名。
     */
    public String store(byte[] data, String extension) throws IOException {
        String ext = extension.startsWith(".") ? extension : "." + extension;
        String filename = UUID.randomUUID() + ext;
        Files.write(root.resolve(filename), data);
        return filename;
    }

    /**
     * 返回文件绝对路径。
     */
    public Path resolve(String filename) {
        return root.resolve(filename);
    }

    /**
     * 读取文件全部文本（用于已落盘文件二次解析）。
     */
    public String readText(String filename) throws IOException {
        return Files.readString(resolve(filename));
    }

    public String getRootPath() {
        return root.toAbsolutePath().toString();
    }
}
