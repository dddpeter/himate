package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.tools.FileStorageService;
import top.dddpeter.himate.tools.FileTools;

import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Locale;

/**
 * 文件预览端点：按绝对路径返回文件原始字节 + 分类头，前端据此选择渲染器
 * （markdown 渲染/html iframe 沙箱/svg 内联/docx-preview/代码高亮/图片/下载卡）。
 *
 * <p>安全口径与读类文件工具完全一致（{@link FileTools#resolveForPreview}）：
 * 真实路径解析 + 允许目录白名单（用户配置 ∪ 项目目录），LocalOnlyFilter 再挡一层来源。
 * 前端不预判格式，以 {@code X-File-Kind} 头为准。
 */
@RestController
@RequestMapping("/api/v1/himate/files")
public class FilePreviewController {

    private static final Logger log = LoggerFactory.getLogger(FilePreviewController.class);

    /** 预览字节硬上限：文本截断交给前端（按 1MB 切片展示），docx/pdf 类大文件直接拒绝读入 */
    private static final long MAX_PREVIEW_BYTES = 32L * 1024 * 1024;

    private final FileTools fileTools;
    private final FileStorageService fileStorage;

    public FilePreviewController(FileTools fileTools, FileStorageService fileStorage) {
        this.fileTools = fileTools;
        this.fileStorage = fileStorage;
    }

    @GetMapping("/preview")
    public ResponseEntity<byte[]> preview(@RequestParam("path") String path) {
        Path file;
        try {
            file = fileTools.resolveForPreview(absoluteOf(path));
        } catch (IllegalArgumentException e) {
            log.info("文件预览拒绝: {}", e.getMessage());
            return jsonError(HttpStatus.FORBIDDEN, e.getMessage());
        }
        if (!Files.isRegularFile(file)) {
            return jsonError(HttpStatus.NOT_FOUND, "文件不存在：" + file);
        }
        long size;
        try {
            size = Files.size(file);
        } catch (Exception e) {
            return jsonError(HttpStatus.INTERNAL_SERVER_ERROR, "读取文件大小失败：" + e.getMessage());
        }
        if (size > MAX_PREVIEW_BYTES) {
            return jsonError(HttpStatus.PAYLOAD_TOO_LARGE,
                    "文件超过预览大小上限（" + (MAX_PREVIEW_BYTES / 1024 / 1024) + "MB）：" + file.getFileName());
        }
        byte[] body;
        try {
            body = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return jsonError(HttpStatus.NOT_FOUND, "文件不存在：" + file);
        } catch (Exception e) {
            return jsonError(HttpStatus.INTERNAL_SERVER_ERROR, "读取文件失败：" + e.getMessage());
        }
        String filename = file.getFileName() == null ? "file" : file.getFileName().toString();
        String encodedName = java.net.URLEncoder.encode(filename, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
        return ResponseEntity.ok()
                .header("X-File-Kind", kindOf(filename))
                .header("X-File-Name", encodedName)
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                .contentType(contentTypeOf(filename))
                .body(body);
    }

    private static ResponseEntity<byte[]> jsonError(HttpStatus status, String message) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(("{\"error\":\"" + message.replace("\"", "'") + "\"}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** 兼容两种 path 形态：绝对路径（agent 写的项目文件）/ 存储相对路径（上传附件，如 abc.docx）。 */
    private String absoluteOf(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.startsWith("/files/")) {
            trimmed = trimmed.substring("/files/".length());
        }
        Path p = Path.of(trimmed);
        return p.isAbsolute() ? trimmed : fileStorage.getRootPath().endsWith("/")
                ? fileStorage.getRootPath() + trimmed
                : fileStorage.getRootPath() + "/" + trimmed;
    }

    /** 预览分类：前端渲染器分发的唯一依据（X-File-Kind）。 */
    static String kindOf(String filename) {
        String ext = extOf(filename);
        return switch (ext) {
            case "md", "markdown" -> "markdown";
            case "html", "htm" -> "html";
            case "svg" -> "svg";
            case "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico" -> "image";
            case "docx" -> "docx";
            // txt/log/json/yaml/代码等一律 text：前端代码高亮展示
            case "txt", "log", "json", "xml", "yml", "yaml", "csv", "ini", "conf",
                 "java", "kt", "ts", "tsx", "js", "jsx", "py", "go", "rs", "c", "h", "cpp",
                 "cs", "sh", "bat", "ps1", "sql", "css", "toml", "properties", "gradle" -> "text";
            default -> "binary";
        };
    }

    private static MediaType contentTypeOf(String filename) {
        return switch (kindOf(filename)) {
            case "html" -> MediaType.TEXT_HTML;
            case "markdown", "text" -> MediaType.TEXT_PLAIN;
            default -> MediaTypeFactory.getMediaType(filename).orElse(MediaType.APPLICATION_OCTET_STREAM);
        };
    }

    private static String extOf(String filename) {
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) {
            return "";
        }
        return filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
