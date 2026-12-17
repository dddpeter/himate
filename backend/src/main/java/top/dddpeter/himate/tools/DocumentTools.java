package top.dddpeter.himate.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.FileInputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 文档解析工具集，通过 {@code @Tool} 暴露给 LLM。
 * 支持 PDF / Word(.docx) / PPT(.pptx)。
 *
 * <p><b>安全</b>：存储根内的相对路径（上传产物）沿用原口径，归一化后不得逃逸根目录；
 * 绝对路径 / {@code ~} 前缀路径按 {@link ShellSettings} 允许目录白名单校验
 * （与 readFile/文件预览同一套口径），白名单外一律拒绝，符号链接按真实路径落地判定。
 */
@Component
public class DocumentTools {

    private static final Logger log = LoggerFactory.getLogger(DocumentTools.class);

    private final FileStorageService fileStorageService;
    private final ShellSettings shellSettings;

    public DocumentTools(FileStorageService fileStorageService, ShellSettings shellSettings) {
        this.fileStorageService = fileStorageService;
        this.shellSettings = shellSettings;
    }

    @Tool("解析指定路径的文档（PDF/Word/PPT），返回纯文本内容。filePath 为存储根内的文件名"
            + "（用户上传的附件），或允许目录内的绝对路径（支持 ~ 前缀）。fileType 为 pdf|word|ppt。")
    public String parseDocument(
            @P("存储根内文件名，或允许目录内的绝对路径（支持 ~ 前缀）") String filePath,
            @P("文件类型：pdf/word/ppt") String fileType) {
        Path resolved;
        try {
            resolved = resolvePath(filePath);
        } catch (IllegalArgumentException e) {
            // 安全校验拒绝：原文案直接返回，不裹「文档解析失败」前缀
            return e.getMessage();
        }
        if (!Files.exists(resolved)) {
            return "文件不存在: " + resolved;
        }
        try {
            String absPath = resolved.toString();
            return switch (fileType == null ? "" : fileType.toLowerCase()) {
                case "pdf" -> parsePdf(absPath);
                case "word", "docx", "doc" -> parseWord(absPath);
                case "ppt", "pptx" -> parsePpt(absPath);
                default -> FilesCompat.readString(resolved);
            };
        } catch (Exception e) {
            log.error("解析文档失败: {} ({})", filePath, fileType, e);
            return "文档解析失败: " + e.getMessage();
        }
    }

    /**
     * 路径解析与安全校验：相对路径维持原存储根口径（归一化后不得逃逸）；
     * 绝对路径 / {@code ~} 前缀先放行存储根内部（兼容既有绝对路径调用），
     * 其余须落在允许目录白名单内——真实路径判定，符号链接绕不过去。
     */
    private Path resolvePath(String filePath) {
        if (filePath == null || filePath.isBlank()) {
            throw new IllegalArgumentException("filePath 不能为空");
        }
        String s = filePath.trim();
        if (!isAbsoluteLike(s)) {
            Path resolved = fileStorageService.resolve(s).toAbsolutePath().normalize();
            // startsWith 按路径段比较，先 normalize 消掉 ../（否则 root/../secret 仍以 root 开头）
            Path rootPath = Path.of(fileStorageService.getRootPath()).toAbsolutePath().normalize();
            if (!resolved.startsWith(rootPath)) {
                log.warn("路径穿越拦截: filePath={}, resolved={}, root={}", s, resolved, rootPath);
                throw new IllegalArgumentException("文件路径不合法");
            }
            // 符号链接落地复核：根内链接指向根外文件同样拒绝
            try {
                Path real = resolved.toRealPath();
                if (!real.startsWith(rootPath)) {
                    log.warn("符号链接逃逸拦截: filePath={}, real={}, root={}", s, real, rootPath);
                    throw new IllegalArgumentException("文件路径不合法");
                }
            } catch (IllegalArgumentException e) {
                throw e;
            } catch (Exception ignore) {
                // 落地失败（悬空链接等）交给后续 exists 检查报「文件不存在」
            }
            return resolved;
        }
        Path real;
        try {
            real = expandHome(s).toAbsolutePath().normalize().toRealPath();
        } catch (Exception e) {
            real = expandHome(s).toAbsolutePath().normalize();
        }
        Path rootPath = Path.of(fileStorageService.getRootPath()).toAbsolutePath().normalize();
        if (real.startsWith(rootPath) || shellSettings.isAllowed(real)) {
            return real;
        }
        log.warn("解析路径不在允许目录内: filePath={}, real={}", s, real);
        throw new IllegalArgumentException("路径不在允许范围内：" + real
                + "（可在 设置 → 本地工具 中添加允许目录）");
    }

    /** 绝对路径形态：POSIX 绝对、{@code ~} 前缀、Windows 盘符。 */
    private static boolean isAbsoluteLike(String s) {
        if (s.startsWith("/") || s.startsWith("~")) {
            return true;
        }
        return s.length() >= 3 && Character.isLetter(s.charAt(0)) && s.charAt(1) == ':'
                && (s.charAt(2) == '/' || s.charAt(2) == '\\');
    }

    /** 展开 {@code ~} 前缀（与 ShellSettings/FileTools 同款，只展开前缀，不解析符号链接）。 */
    private static Path expandHome(String raw) {
        String home = System.getProperty("user.home");
        if (raw.equals("~")) {
            return Path.of(home);
        }
        if (raw.startsWith("~/") || raw.startsWith("~\\")) {
            return Path.of(home + raw.substring(1));
        }
        return Path.of(raw);
    }

    public String parsePdf(String absolutePath) throws Exception {
        try (org.apache.pdfbox.pdmodel.PDDocument doc = Loader.loadPDF(new java.io.File(absolutePath))) {
            PDFTextStripper stripper = new PDFTextStripper();
            String text = stripper.getText(doc);
            log.debug("PDF 解析完成: {} 字符", text.length());
            return text;
        }
    }

    public String parseWord(String absolutePath) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (FileInputStream fis = new FileInputStream(absolutePath);
             XWPFDocument doc = new XWPFDocument(fis)) {
            for (XWPFParagraph p : doc.getParagraphs()) {
                sb.append(p.getText()).append('\n');
            }
        }
        log.debug("Word 解析完成: {} 字符", sb.length());
        return sb.toString();
    }

    public String parsePpt(String absolutePath) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (FileInputStream fis = new FileInputStream(absolutePath);
             XMLSlideShow ppt = new XMLSlideShow(fis)) {
            int idx = 1;
            for (XSLFSlide slide : ppt.getSlides()) {
                sb.append("=== 第 ").append(idx++).append(" 页 ===\n");
                slide.getShapes().forEach(shape -> {
                    if (shape instanceof org.apache.poi.xslf.usermodel.XSLFTextShape ts) {
                        sb.append(ts.getText()).append('\n');
                    }
                });
            }
        }
        log.debug("PPT 解析完成: {} 字符", sb.length());
        return sb.toString();
    }

    /** 兼容性文件读取（内联，避免额外 import 冲突）。 */
    private static final class FilesCompat {
        static String readString(Path path) throws Exception {
            return java.nio.file.Files.readString(path);
        }
    }
}
