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
import top.dddpeter.himate.service.OfficePreviewService;
import top.dddpeter.himate.tools.FileStorageService;
import top.dddpeter.himate.tools.FileTools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * 文件预览端点：按绝对路径返回文件原始字节 + 分类头，前端据此选择渲染器
 * （markdown 渲染/html iframe 沙箱/svg 内联/docx-preview/代码高亮/图片/下载卡；
 * 目录则返回 X-File-Kind: directory 的 JSON 清单，前端渲染可点击的目录列表）。
 *
 * <p>安全口径与读类文件工具完全一致（{@link FileTools#resolveForPreview}）：
 * 真实路径解析 + 允许目录白名单（用户配置 ∪ 项目目录），LocalOnlyFilter 再挡一层来源。
 * 前端不预判格式，以 {@code X-File-Kind} 头为准。
 */
@RestController
@RequestMapping("/api/v1/himate/files")
public class FilePreviewController {

    private static final Logger log = LoggerFactory.getLogger(FilePreviewController.class);

    /** 预览字节硬上限：文本类服务端截断（见 TEXT_PREVIEW_BYTES），docx/pdf 类大文件直接拒绝读入 */
    private static final long MAX_PREVIEW_BYTES = 32L * 1024 * 1024;

    /** 文本类预览只读头部 1MB：全文发给前端时 res.text() 要解析全部字节，大文件卡顿（2026-12-09 KNOWN-ISSUE） */
    private static final int TEXT_PREVIEW_BYTES = 1024 * 1024;

    /** 文本类 kind（这些走前端切片展示，服务端截断安全；image/docx/binary 需要完整字节） */
    private static final java.util.Set<String> TEXT_KINDS = java.util.Set.of("text", "markdown", "html", "svg");

    private final FileTools fileTools;
    private final FileStorageService fileStorage;
    private final OfficePreviewService officePreview;

    public FilePreviewController(FileTools fileTools, FileStorageService fileStorage,
            OfficePreviewService officePreview) {
        this.fileTools = fileTools;
        this.fileStorage = fileStorage;
        this.officePreview = officePreview;
    }

    @GetMapping("/preview")
    public ResponseEntity<byte[]> preview(@RequestParam("path") String path,
            @RequestParam(value = "from", required = false) Integer from) {
        Path file;
        try {
            file = fileTools.resolveForPreview(absoluteOf(path));
        } catch (IllegalArgumentException e) {
            log.info("文件预览拒绝: {}", e.getMessage());
            return jsonError(HttpStatus.FORBIDDEN, e.getMessage());
        }
        // 目录：返回 X-File-Kind: directory 的 JSON 清单（区分文件/目录，目录可继续点进去）
        if (Files.isDirectory(file)) {
            return directoryListing(file);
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
        String filename = file.getFileName() == null ? "file" : file.getFileName().toString();
        String kind = kindOf(filename);
        // Office 预览路径：xlsx 结构化 / ppt、doc 双路（soffice→PDF 或结构化降级）
        if (isOfficePreviewKind(kind)) {
            return officePreview(file, filename, kind, from == null ? 0 : from);
        }
        boolean truncatedText = false;
        byte[] body;
        try {
            if (TEXT_KINDS.contains(kind) && size > TEXT_PREVIEW_BYTES) {
                body = readHead(file, TEXT_PREVIEW_BYTES);
                truncatedText = true;
            } else {
                body = Files.readAllBytes(file);
            }
        } catch (NoSuchFileException e) {
            return jsonError(HttpStatus.NOT_FOUND, "文件不存在：" + file);
        } catch (Exception e) {
            return jsonError(HttpStatus.INTERNAL_SERVER_ERROR, "读取文件失败：" + e.getMessage());
        }
        String encodedName = java.net.URLEncoder.encode(filename, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
        ResponseEntity.BodyBuilder resp = ResponseEntity.ok()
                .header("X-File-Kind", kind)
                .header("X-File-Name", encodedName)
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline");
        if (truncatedText) {
            resp.header("X-File-Truncated", "true");
        }
        return resp.contentType(contentTypeOf(filename)).body(body);
    }

    // ------------------------------------------------------------------
    // Office 预览路径（xlsx/ppt/doc/pdf，DESIGN §3）
    // ------------------------------------------------------------------

    /** 走 OfficePreviewService 的 kind（其余走上方原始字节直出） */
    private static boolean isOfficePreviewKind(String kind) {
        return kind.equals("xlsx") || kind.equals("ppt") || kind.equals("doc") || kind.equals("pdf");
    }

    /**
     * Office 预览编排：xlsx→结构化 JSON；pdf→原始字节直出（%PDF 魔数校验）；
     * ppt/doc→soffice 优先转 PDF（成功回 kind=pdf + X-Preview-Via 头），失败或未装降级结构化 JSON。
     * 全部 no-store；魔数预检挡伪装文件。OfficePreviewService 人话异常→400 JSON。
     */
    private ResponseEntity<byte[]> officePreview(Path file, String filename, String kind, int from) {
        String ext = extOf(filename);
        try {
            officePreview.verifyOfficeMagic(file, ext);
        } catch (IllegalStateException e) {
            return jsonError(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        if (kind.equals("xlsx")) {
            String key = OfficePreviewService.cacheKey(file, "xlsx", from);
            OfficePreviewService.CachedBody hit = officePreview.cached(key);
            if (hit != null) {
                return okResponse(MediaType.APPLICATION_JSON, "xlsx", null, hit.json(), filename, null, null);
            }
            String json = officePreview.extractExcel(file, from);
            officePreview.cachePut(key, new OfficePreviewService.CachedBody(
                    "xlsx", null, json, "application/json", null));
            return okResponse(MediaType.APPLICATION_JSON, "xlsx", null, json, filename, null, null);
        }
        if (kind.equals("pdf")) {
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(file);
            } catch (IOException e) {
                return jsonError(HttpStatus.INTERNAL_SERVER_ERROR, "读取文件失败：" + e.getMessage());
            }
            if (bytes.length < 5 || bytes[0] != '%' || bytes[1] != 'P' || bytes[2] != 'D' || bytes[3] != 'F') {
                return jsonError(HttpStatus.BAD_REQUEST, "文件损坏或不是有效的 pdf 文件");
            }
            return okResponse(MediaType.APPLICATION_PDF, "pdf", bytes, null, filename, null, null);
        }
        // ppt/doc 双路：soffice 优先（单次 10–60s，LRU 缓存是重复预览的刚需）
        String key = OfficePreviewService.cacheKey(file, "office");
        OfficePreviewService.CachedBody hit = officePreview.cached(key);
        if (hit != null) {
            MediaType cachedType = hit.contentType().contains("pdf")
                    ? MediaType.APPLICATION_PDF : MediaType.APPLICATION_JSON;
            return okResponse(cachedType, hit.type(), hit.bytes(), hit.json(), filename, null, hit.fallback());
        }
        if (officePreview.detectSoffice() != null) {
            try {
                byte[] pdf = officePreview.convertToPdf(file, ext);
                officePreview.cachePut(key, new OfficePreviewService.CachedBody(
                        "pdf", pdf, null, "application/pdf", null));
                return okResponse(MediaType.APPLICATION_PDF, "pdf", pdf, null, filename,
                        "soffice", null);
            } catch (IllegalStateException e) {
                log.info("soffice 转换失败，降级结构化预览: {} ({})", filename, e.getMessage());
                // 转换失败与未装 LibreOffice 是两种降级原因，前端提示条文案要分开
                String json = kind.equals("ppt")
                        ? officePreview.extractSlides(file)
                        : officePreview.extractDocStyled(file);
                officePreview.cachePut(key, new OfficePreviewService.CachedBody(
                        kind, null, json, "application/json", "convert-failed"));
                return okResponse(MediaType.APPLICATION_JSON, kind, null, json, filename, null, "convert-failed");
            }
        }
        String json = kind.equals("ppt")
                ? officePreview.extractSlides(file)
                : officePreview.extractDocStyled(file);
        officePreview.cachePut(key, new OfficePreviewService.CachedBody(
                kind, null, json, "application/json", "no-libreoffice"));
        return okResponse(MediaType.APPLICATION_JSON, kind, null, json, filename, null, "no-libreoffice");
    }

    /** 统一响应构造：X-File-Kind + X-File-Name + no-store + inline（via 非空时加 X-Preview-Via）。
     *  fallback 非空时加 X-Preview-Fallback：ppt/doc 走结构化降级路线的原因（前端提示条用）。 */
    private static ResponseEntity<byte[]> okResponse(MediaType contentType, String kind,
            byte[] bytes, String json, String filename, String via, String fallback) {
        byte[] body = bytes != null ? bytes : json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String encodedName = java.net.URLEncoder.encode(filename, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
        ResponseEntity.BodyBuilder resp = ResponseEntity.ok()
                .header("X-File-Kind", kind)
                .header("X-File-Name", encodedName)
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline")
                .header(HttpHeaders.CACHE_CONTROL, "no-store");
        if (via != null && !via.isEmpty()) {
            resp.header("X-Preview-Via", via);
        }
        if (fallback != null && !fallback.isEmpty()) {
            resp.header("X-Preview-Fallback", fallback);
        }
        return resp.contentType(contentType).body(body);
    }

    /**
     * 只读文件头部 limit 字节（文本类大文件预览截断）：整读 32MB 再由前端切片，
     * res.text() 的解析代价照样发生——卡顿治标不治本。回退到 UTF-8 字符边界，
     * 避免多字节字符被切半后在文本尾部出 �。
     */
    /** 包可见便于单测：只读文件头部 limit 字节 + UTF-8 字符边界回退 */
    static byte[] readHead(Path file, int limit) throws IOException {
        byte[] buf = new byte[limit];
        int off = 0;
        try (java.io.InputStream in = Files.newInputStream(file)) {
            while (off < limit) {
                int n = in.read(buf, off, limit - off);
                if (n == -1) {
                    return java.util.Arrays.copyOf(buf, off);
                }
                off += n;
            }
        }
        // 字符边界回退：先剥被切断的续字节（10xxxxxx），再剥失去续字节的引导字节
        int end = off;
        while (end > 0 && (buf[end - 1] & 0xC0) == 0x80) {
            end--;
        }
        if (end > 0 && (buf[end - 1] & 0x80) != 0) {
            end--;
        }
        return end > 0 ? java.util.Arrays.copyOf(buf, end) : buf;
    }

    private static ResponseEntity<byte[]> jsonError(HttpStatus status, String message) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(("{\"error\":\"" + message.replace("\"", "'") + "\"}")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** 目录清单条目上限：预览面板滚动列表够用，超出截断并打标 */
    private static final int MAX_LIST_ENTRIES = 500;

    /**
     * 目录清单：X-File-Kind: directory + JSON（path/entries/truncated）。
     * 条目分目录在前、文件在后（与 list_dir 工具人话输出同款次序），文件带字节大小；
     * 每条带创建/修改时间（epoch 毫秒），前端据此展示时间列并提供下载入口；
     * 前端点条目再走本端点——子目录嵌套进下一层清单，文件进常规预览，白名单逐层把关。
     */
    private static ResponseEntity<byte[]> directoryListing(Path dir) {
        List<String> dirs = new ArrayList<>();
        List<String> files = new ArrayList<>();
        int truncated = 0;
        try (Stream<Path> children = Files.list(dir)) {
            for (Path c : (Iterable<Path>) children.sorted()::iterator) {
                boolean isDir = Files.isDirectory(c);
                if (dirs.size() + files.size() >= MAX_LIST_ENTRIES) {
                    truncated++;
                    continue;
                }
                String name = c.getFileName() == null ? c.toString() : c.getFileName().toString();
                if (isDir) {
                    dirs.add("{\"name\":\"" + jsonEscape(name) + "\",\"kind\":\"directory\""
                            + timesJson(c) + "}");
                } else {
                    files.add("{\"name\":\"" + jsonEscape(name) + "\",\"kind\":\"file\",\"size\":"
                            + Files.size(c) + timesJson(c) + "}");
                }
            }
        } catch (Exception e) {
            return jsonError(HttpStatus.INTERNAL_SERVER_ERROR, "读取目录失败：" + e.getMessage());
        }
        String dirName = dir.getFileName() == null ? "directory" : dir.getFileName().toString();
        String encodedName = java.net.URLEncoder.encode(dirName, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
        String body = "{\"kind\":\"directory\",\"path\":\"" + jsonEscape(dir.toString())
                + "\",\"entries\":[" + String.join(",", dirs) + (dirs.isEmpty() || files.isEmpty() ? "" : ",")
                + String.join(",", files) + "],\"truncated\":" + (truncated > 0) + "}";
        return ResponseEntity.ok()
                .header("X-File-Kind", "directory")
                .header("X-File-Name", encodedName)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * 条目时间戳（epoch 毫秒）：createdAt=创建时间、modifiedAt=修改时间。
     * 读属性失败（部分文件系统不提供创建时间）时省略该字段，不影响整条清单。
     */
    private static String timesJson(Path p) {
        StringBuilder sb = new StringBuilder();
        try {
            sb.append(",\"createdAt\":")
                    .append(Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes.class)
                            .creationTime().toMillis());
        } catch (Exception ignored) { /* 无创建时间则省略 */ }
        try {
            sb.append(",\"modifiedAt\":").append(Files.getLastModifiedTime(p).toMillis());
        } catch (Exception ignored) { /* 无修改时间则省略 */ }
        return sb.toString();
    }

    /** JSON 字符串转义：反斜杠/引号/控制字符（文件名可含任意合法字符） */
    private static String jsonEscape(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        sb.append(String.format("\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                }
            }
        }
        return sb.toString();
    }

    /** 兼容三种 path 形态：~ 开头（agent 的人话 home 记法，如 ~/ai_files/x.md）/
     * 绝对路径（agent 写的项目文件）/ 存储相对路径（上传附件，如 abc.docx）。 */
    private String absoluteOf(String raw) {
        return absoluteOf(raw, fileStorage.getRootPath());
    }

    /** 纯函数（便于单测）：~ 展开语义与 {@link FileTools} 的 expand 一致——`~`、`~/`、`~\` 均以 home 为基。
     *  不展开时 agent 写出的 ~/... 会被当存储相对路径拼成 /data/files/~/...，预览必 404（2026-12-09 用户报障）。 */
    static String absoluteOf(String raw, String storageRoot) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.isEmpty()) {
            // Path.of("") 会抛异常：空 path 直接落存储根（与旧行为「拼根目录」兼容）
            return joinStorageRelative(storageRoot, "");
        }
        if (trimmed.startsWith("/files/")) {
            trimmed = trimmed.substring("/files/".length());
        }
        String home = System.getProperty("user.home");
        if (trimmed.equals("~")) {
            return home;
        }
        if (trimmed.startsWith("~/") || trimmed.startsWith("~\\")) {
            // substring(1) 保留 ~/ 后的原始分隔符；home 自身末尾不会带分隔符（OS 惯例）
            return home + trimmed.substring(1);
        }
        Path p = Path.of(trimmed);
        // Windows 的 isAbsolute 要求盘符：POSIX 风格 "/works/..." 会被判相对而拼进存储根
        // （2026-12-09 devtest 红灯：绝对路径用例返回 /data/files//works/...），斜杠开头一律视为绝对
        if (p.isAbsolute() || trimmed.startsWith("/") || trimmed.startsWith("\\")) {
            return trimmed;
        }
        // 存储相对路径拼到根目录下（分隔符跟随 root 风格，见 joinStorageRelative）
        return joinStorageRelative(storageRoot, trimmed);
    }

    /** 存储相对路径拼根目录：分隔符跟随 root 风格（Windows 反斜杠 / POSIX 斜杠），
     *  拼接结果保持单一风格，避免混用分隔符的路径在展示与下游比较时形态漂移。 */
    private static String joinStorageRelative(String root, String rel) {
        if (root.endsWith("/") || root.endsWith("\\")) {
            return root + rel;
        }
        return root.contains("\\") ? root + "\\" + rel : root + "/" + rel;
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
            case "pdf" -> "pdf";
            case "xlsx", "xls" -> "xlsx";
            case "ppt", "pptx" -> "ppt";
            case "doc" -> "doc";
            // txt/log/json/yaml/代码等一律 text：前端代码高亮展示
            case "txt", "log", "json", "xml", "yml", "yaml", "csv", "ini", "conf",
                 "java", "kt", "ts", "tsx", "js", "jsx", "py", "go", "rs", "c", "h", "cpp",
                 "cs", "sh", "bat", "ps1", "sql", "css", "toml", "properties", "gradle",
                 // 2026-12-17 补：常见文本后缀曾一律落 binary（「暂不支持预览」），按内容实为纯文本
                 "mdown", "mkd", "rst", "adoc",                        // 轻量标记
                 "scss", "sass", "less", "styl", "vue", "svelte", "astro", // 前端组件/样式
                 "dart", "swift", "scala", "m", "mm", "pl", "pm", "lua", "rb", "php", // 语言
                 "r", "jl", "ex", "exs", "erl", "hs", "clj", "scm", "groovy",
                 "cjs", "mjs", "mts", "cts",                          // JS 变体
                 "hpp", "cc", "cxx", "hh",                            // C/C++ 变体
                 "tf", "tfvars", "hcl",                               // 基础设施
                 "env", "editorconfig", "npmrc", "gitignore", "dockerignore", // 点文件（带扩展名形态）
                 "lock", "gemfile", "procfile", "browserslistrc",
                 "diff", "patch",                                    // 补丁
                 "tex", "bib", "srt", "vtt", "lrc",                  // 排版/字幕
                 "as", "asm", "s", "v", "sv", "vhdl",                // 硬件/脚本
                 "proto", "graphql", "gql", "thrift", "wsdl",        // 接口定义
                 "cfg", "cnf", "prefs", "list", "desktop", "service", "socket", "timer", // 系统配置
                 "strings", "po", "pot" -> "text";
            default -> isBareTextFilename(filename) ? "text" : "binary";
        };
    }

    /**
     * 无扩展名的常见裸文件名（约定俗成的文本文件）：Makefile/Dockerfile/.gitignore 这类。
     * extOf 对无点号或点号在首位（.gitignore）返回空串，switch 落 default——曾一律 binary。
     */
    private static boolean isBareTextFilename(String filename) {
        String base = filename;
        int slash = Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\'));
        if (slash >= 0) {
            base = filename.substring(slash + 1);
        }
        String lower = base.toLowerCase(Locale.ROOT);
        // 无扩展名形式（点名即类型；CMakeLists.txt 有 .txt 扩展名，已由 txt 分支覆盖）。
        // Dockerfile.dev / Makefile.win 等带后缀变体：点后部分不是已知扩展名时也视为文本
        if (lower.equals("makefile") || lower.equals("gnumakefile") || lower.equals("dockerfile")
                || lower.equals("jenkinsfile") || lower.equals("brewfile") || lower.equals("justfile")
                || lower.equals("vagrantfile") || lower.equals("rakefile") || lower.equals("gemfile")
                || lower.equals("procfile")) {
            return true;
        }
        String stem = lower;
        int dot = lower.indexOf('.');
        if (dot > 0) {
            stem = lower.substring(0, dot);
        }
        if (stem.equals("makefile") || stem.equals("dockerfile") || stem.equals("jenkinsfile")) {
            // Dockerfile.dev：dev 不在已知二进制扩展名里（bin/png 之类仍走 binary）
            String tail = dot > 0 ? lower.substring(dot + 1) : "";
            return !tail.equals("bin") && !tail.equals("exe") && !tail.isEmpty();
        }
        // 点前缀配置文件（.env / .gitignore / .npmrc / .browserslistrc …）；无第二个点
        if (lower.startsWith(".") && !lower.equals(".") && lower.indexOf('.', 1) < 0) {
            return true;
        }
        return false;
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
