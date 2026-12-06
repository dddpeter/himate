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
import java.nio.file.Path;

/**
 * 文档解析工具集，通过 {@code @Tool} 暴露给 LLM。
 * 支持 PDF / Word(.docx) / PPT(.pptx)。
 *
 * <p><b>安全</b>：filePath 由 {@link FileStorageService#resolve} 统一解析到存储根目录，
 * 并校验结果路径不得逃逸出根目录（防路径穿越）。
 */
@Component
public class DocumentTools {

    private static final Logger log = LoggerFactory.getLogger(DocumentTools.class);
    /** 单文档最大提取字符数，防止超长文本撑爆上下文 */
    private static final int MAX_CHARS = 50_000;

    private final FileStorageService fileStorageService;

    public DocumentTools(FileStorageService fileStorageService) {
        this.fileStorageService = fileStorageService;
    }

    @Tool("解析指定路径的文档（PDF/Word/PPT），返回纯文本内容。filePath 为本地文件名，fileType 为 pdf|word|ppt。")
    public String parseDocument(
            @P("本地文件名") String filePath,
            @P("文件类型：pdf/word/ppt") String fileType) {
        try {
            Path resolved = fileStorageService.resolve(filePath).toAbsolutePath().normalize();
            // 安全校验：归一化后的绝对路径必须在存储根目录下（startsWith 按路径段比较，
            // 先 normalize 才能消掉 ../，否则 root/../secret 仍以 root 开头）
            Path rootPath = Path.of(fileStorageService.getRootPath()).toAbsolutePath().normalize();
            if (!resolved.startsWith(rootPath)) {
                log.warn("路径穿越拦截: filePath={}, resolved={}, root={}", filePath, resolved, rootPath);
                return "文件路径不合法";
            }
            String absPath = resolved.toString();
            String text = switch (fileType == null ? "" : fileType.toLowerCase()) {
                case "pdf" -> parsePdf(absPath);
                case "word", "docx", "doc" -> parseWord(absPath);
                case "ppt", "pptx" -> parsePpt(absPath);
                default -> FilesCompat.readString(resolved);
            };
            return truncate(text);
        } catch (Exception e) {
            log.error("解析文档失败: {} ({})", filePath, fileType, e);
            return "文档解析失败: " + e.getMessage();
        }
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

    private String truncate(String text) {
        if (text.length() <= MAX_CHARS) {
            return text;
        }
        return text.substring(0, MAX_CHARS) + "\n\n... (文档过长，已截断)";
    }

    /** 兼容性文件读取（内联，避免额外 import 冲突）。 */
    private static final class FilesCompat {
        static String readString(Path path) throws Exception {
            return java.nio.file.Files.readString(path);
        }
    }
}
