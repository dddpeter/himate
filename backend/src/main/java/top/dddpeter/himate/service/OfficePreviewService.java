package top.dddpeter.himate.service;

import org.apache.poi.EncryptedDocumentException;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.usermodel.CharacterRun;
import org.apache.poi.hwpf.usermodel.Paragraph;
import org.apache.poi.hwpf.usermodel.Range;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.sl.usermodel.PaintStyle;
import org.apache.poi.sl.usermodel.Shape;
import org.apache.poi.sl.usermodel.Slide;
import org.apache.poi.sl.usermodel.SlideShow;
import org.apache.poi.sl.usermodel.TextParagraph;
import org.apache.poi.sl.usermodel.TextRun;
import org.apache.poi.sl.usermodel.TextShape;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.awt.Color;
import java.awt.geom.Rectangle2D;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 办公文档预览：xlsx 结构化提取 / ppt 与 doc 降级结构化提取 / soffice 可用时的 PDF 转换。
 *
 * <p>双路决策由 Controller 编排：ppt/pptx/doc 在 soffice 可用且转换成功时返回 PDF 字节
 * （kind=pdf 高保真），否则用本类的结构化 JSON 降级。xlsx 只走结构化提取。
 *
 * <p>所有解析异常统一翻译为人话 IllegalStateException（Controller 转 400 JSON）。
 */
@Service
public class OfficePreviewService {

    private static final Logger log = LoggerFactory.getLogger(OfficePreviewService.class);

    /** xlsx 行窗口大小（Q4 定案 2000） */
    static final int EXCEL_ROWS_PER_WINDOW = 2000;

    /** xlsx 列截断上限，超出打标 colsTruncated */
    static final int EXCEL_MAX_COLS = 64;

    /** ppt 结构化页数钳制 */
    static final int MAX_SLIDES = 500;

    /** doc 提取字符上限，超出打标 truncated */
    static final int DOC_MAX_CHARS = 1_000_000;

    /** soffice 单次转换超时（秒） */
    static final int SOFFICE_TIMEOUT_SECONDS = 120;

    /** soffice 并发上限 */
    private final Semaphore sofficeSlots = new Semaphore(2);

    /** 配置项 himate.preview.soffice 指定的可执行路径（可空） */
    private final String sofficeConfigured;

    private volatile String sofficePath;
    private volatile boolean sofficeProbed;

    public OfficePreviewService(@Value("${himate.preview.soffice:}") String sofficeConfigured) {
        this.sofficeConfigured = sofficeConfigured == null ? "" : sofficeConfigured.trim();
    }

    // ------------------------------------------------------------------
    // xlsx / xls：POI 提取 → §1.2 JSON（公式读缓存值，DataFormatter）
    // ------------------------------------------------------------------

    /**
     * Excel 结构化提取。行窗口 [from, from+2000) 循环内钳制（不先全读再截）；
     * 空行跳过、窗口内行序即输出序。未命中窗口缓存时重新打开文件从 from 行起取。
     */
    public String extractExcel(Path file, int from) {
        if (from < 0) {
            from = 0;
        }
        try (Workbook wb = WorkbookFactory.create(file.toFile())) {
            StringBuilder sb = new StringBuilder(8192);
            sb.append("{\"sheets\":[");
            boolean firstSheet = true;
            for (Sheet sheet : wb) {
                if (!firstSheet) {
                    sb.append(',');
                }
                firstSheet = false;
                appendSheet(sb, sheet, from);
            }
            if (firstSheet) {
                throw new IllegalStateException("Excel 文件没有任何工作表，无法预览");
            }
            sb.append("]}");
            return sb.toString();
        } catch (EncryptedDocumentException e) {
            throw new IllegalStateException("文件已加密，无法预览，请下载后用 Office 打开");
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Excel 提取失败: {}", file, e);
            throw new IllegalStateException("Excel 文件无法读取，可能已损坏或格式不受支持");
        }
    }

    private static void appendSheet(StringBuilder sb, Sheet sheet, int from) {
        DataFormatter fmt = new DataFormatter();
        int totalRows = sheet.getLastRowNum() + 1;
        int windowEnd = Math.min(from + EXCEL_ROWS_PER_WINDOW, totalRows);
        boolean colsTruncated = false;
        sb.append("{\"name\":\"").append(jsonEscape(sheet.getSheetName()))
                .append("\",\"from\":").append(from)
                .append(",\"rows\":[");
        boolean firstRow = true;
        for (int r = from; r < windowEnd; r++) {
            Row row = sheet.getRow(r);
            if (row == null) {
                continue;
            }
            int lastCell = row.getLastCellNum();
            if (lastCell > EXCEL_MAX_COLS) {
                colsTruncated = true;
                lastCell = EXCEL_MAX_COLS;
            }
            if (!firstRow) {
                sb.append(',');
            }
            firstRow = false;
            sb.append('[');
            for (int c = 0; c < lastCell; c++) {
                if (c > 0) {
                    sb.append(',');
                }
                sb.append('"').append(jsonEscape(cellText(row.getCell(c), fmt))).append('"');
            }
            sb.append(']');
        }
        sb.append("],\"totalRows\":").append(totalRows)
                .append(",\"hasMore\":").append(totalRows > windowEnd)
                .append(",\"nextFrom\":").append(windowEnd)
                .append(",\"colsTruncated\":").append(colsTruncated)
                .append('}');
    }

    private static String cellText(org.apache.poi.ss.usermodel.Cell cell, DataFormatter fmt) {
        if (cell == null) {
            return "";
        }
        try {
            return fmt.formatCellValue(cell);
        } catch (Exception e) {
            return "";
        }
    }

    // ------------------------------------------------------------------
    // ppt / pptx：结构化提取 → §1.3 JSON（降级路线；XSLF/HSLF 共用 POI 通用接口）
    // ------------------------------------------------------------------

    /** 提取每页文本形状：坐标 pt + 段落 runs 样式。只收 TextShape，图片/图表不收（降级口径）。 */
    public String extractSlides(Path file) {
        try (SlideShow<?, ?> show = openSlideShow(file)) {
            List<Slide<?, ?>> slides = slidesOf(show);
            if (slides.size() > MAX_SLIDES) {
                throw new IllegalStateException("幻灯片超过 " + MAX_SLIDES
                        + " 页，请下载原文件查看");
            }
            java.awt.Dimension pageSize = show.getPageSize();
            StringBuilder sb = new StringBuilder(4096);
            sb.append("{\"width\":").append(pageSize.width)
                    .append(",\"height\":").append(pageSize.height)
                    .append(",\"slides\":[");
            boolean firstSlide = true;
            for (int i = 0; i < slides.size(); i++) {
                if (!firstSlide) {
                    sb.append(',');
                }
                firstSlide = false;
                sb.append("{\"index\":").append(i).append(",\"shapes\":[");
                boolean firstShape = true;
                for (Shape shape : slides.get(i).getShapes()) {
                    if (!(shape instanceof TextShape)) {
                        continue;
                    }
                    TextShape ts = (TextShape) shape;
                    if (ts.getTextParagraphs().isEmpty()) {
                        continue;
                    }
                    if (!firstShape) {
                        sb.append(',');
                    }
                    firstShape = false;
                    appendShape(sb, ts);
                }
                sb.append("]}");
            }
            sb.append("],\"truncated\":false}");
            return sb.toString();
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.warn("ppt 提取失败: {}", file, e);
            throw new IllegalStateException("演示文稿无法读取，可能已加密或格式不受支持");
        }
    }

    /** XMLSlideShow（pptx）与 HSLFSlideShow（ppt legacy）都实现通用 SlideShow 接口。 */
    private static SlideShow<?, ?> openSlideShow(Path file) throws IOException {
        String name = file.getFileName() == null ? "" : file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".pptx")) {
            return new XMLSlideShow(Files.newInputStream(file));
        }
        return new org.apache.poi.hslf.usermodel.HSLFSlideShow(
                new org.apache.poi.poifs.filesystem.POIFSFileSystem(Files.newInputStream(file)));
    }

    @SuppressWarnings("unchecked")
    private static List<Slide<?, ?>> slidesOf(SlideShow<?, ?> show) {
        return (List<Slide<?, ?>>) (List<?>) show.getSlides();
    }

    private static void appendShape(StringBuilder sb, TextShape shape) {
        Rectangle2D anchor = shape.getAnchor();
        sb.append(String.format(Locale.ROOT, "{\"x\":%.1f,\"y\":%.1f,\"w\":%.1f,\"h\":%.1f,\"runs\":[",
                anchor.getX(), anchor.getY(), anchor.getWidth(), anchor.getHeight()));
        boolean firstRun = true;
        for (TextParagraph para : (List<TextParagraph>) shape.getTextParagraphs()) {
            String align = alignOf(para.getTextAlign());
            for (TextRun run : (List<TextRun>) para.getTextRuns()) {
                if (run.getRawText() == null || run.getRawText().isEmpty()) {
                    continue;
                }
                if (!firstRun) {
                    sb.append(',');
                }
                firstRun = false;
                appendRun(sb, run, align);
            }
        }
        sb.append("]}");
    }

    private static void appendRun(StringBuilder sb, TextRun run, String align) {
        Double size = run.getFontSize();
        sb.append("{\"text\":\"").append(jsonEscape(run.getRawText())).append('"')
                .append(",\"size\":").append(size == null ? "null" : size.intValue())
                .append(",\"bold\":").append(run.isBold())
                .append(",\"italic\":").append(run.isItalic())
                .append(",\"color\":").append(colorOf(run))
                .append(",\"align\":\"").append(align).append("\"}");
    }

    /** TextRun#getFontColor 通用接口返回 PaintStyle；非纯色（图案/渐变）按 null 继承前端默认。 */
    private static String colorOf(TextRun run) {
        PaintStyle paint = run.getFontColor();
        if (paint instanceof PaintStyle.SolidPaint) {
            Color c = ((PaintStyle.SolidPaint) paint).getSolidColor().getColor();
            return String.format(Locale.ROOT, "\"%02X%02X%02X\"", c.getRed(), c.getGreen(), c.getBlue());
        }
        return "null";
    }

    private static String alignOf(TextParagraph.TextAlign align) {
        if (align == null) {
            return "left";
        }
        return switch (align) {
            case CENTER -> "center";
            case RIGHT, JUSTIFY, JUSTIFY_LOW -> "right";
            default -> "left";
        };
    }

    // ------------------------------------------------------------------
    // doc：HWPF 提取 → §1.4 JSON（降级路线）
    // ------------------------------------------------------------------

    /** 逐段逐 CharacterRun 提取；size 半点转 pt；color 一律 null（索引色查表不可靠，降级保真度不追）。 */
    public String extractDocStyled(Path file) {
        try (HWPFDocument doc = new HWPFDocument(new POIFSFileSystem(Files.newInputStream(file)))) {
            Range range = doc.getRange();
            int n = range.numParagraphs();
            StringBuilder sb = new StringBuilder(Math.min(DOC_MAX_CHARS + 8192, 1 << 21));
            sb.append("{\"paragraphs\":[");
            boolean firstPara = true;
            int chars = 0;
            boolean truncated = false;
            for (int i = 0; i < n && !truncated; i++) {
                Paragraph para = range.getParagraph(i);
                int just = para.getJustification();
                String align = just == 1 ? "center" : just == 2 ? "right" : "left";
                StringBuilder runs = new StringBuilder(256);
                boolean firstRun = true;
                for (int j = 0; j < para.numCharacterRuns(); j++) {
                    CharacterRun run = para.getCharacterRun(j);
                    String text = run.text();
                    if (text == null || text.isEmpty()) {
                        continue;
                    }
                    // 控制字符（0x07 单元格结束、0x0D 段落标记等）清理为可读形态
                    text = sanitizeDocText(text);
                    if (text.isEmpty()) {
                        continue;
                    }
                    if (chars + text.length() > DOC_MAX_CHARS) {
                        text = text.substring(0, Math.max(0, DOC_MAX_CHARS - chars));
                        truncated = true;
                    }
                    chars += text.length();
                    if (!firstRun) {
                        runs.append(',');
                    }
                    firstRun = false;
                    // doc 字号单位是半点：12pt = 24
                    int sizePt = run.getFontSize() > 0 ? run.getFontSize() / 2 : 0;
                    runs.append("{\"text\":\"").append(jsonEscape(text)).append('"')
                            .append(",\"bold\":").append(run.isBold())
                            .append(",\"italic\":").append(run.isItalic())
                            .append(",\"size\":").append(sizePt)
                            .append(",\"color\":null}");
                    if (truncated) {
                        break;
                    }
                }
                if (!firstPara) {
                    sb.append(',');
                }
                firstPara = false;
                sb.append("{\"align\":\"").append(align).append("\",\"runs\":[").append(runs).append("]}");
            }
            sb.append("],\"truncated\":").append(truncated).append('}');
            return sb.toString();
        } catch (Exception e) {
            log.warn("doc 提取失败: {}", file, e);
            throw new IllegalStateException("Word 文档无法读取，可能已加密或格式不受支持");
        }
    }

    /** doc 二进制文本里的控制字符（单元格分隔、段落标记等）替换为空格，避免 JSON 里出现乱码。 */
    private static String sanitizeDocText(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == 0x0B || ch == 0x0C) {
                sb.append('\n');
            } else if (ch < 0x20 && ch != '\n' && ch != '\t') {
                continue;
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // soffice：探测 + 转换（抄 hqins-coworker 生产实现并裁剪）
    // ------------------------------------------------------------------

    /** 探测 soffice：配置路径 → PATH → 常见安装位置。null=未安装（走结构化降级）。结果进程内缓存。 */
    public String detectSoffice() {
        if (sofficeProbed) {
            return sofficePath;
        }
        synchronized (this) {
            if (sofficeProbed) {
                return sofficePath;
            }
            sofficePath = probeSoffice();
            sofficeProbed = true;
            log.info("soffice 探测结果: {}", sofficePath == null ? "未安装（预览走结构化降级）" : sofficePath);
            return sofficePath;
        }
    }

    private String probeSoffice() {
        List<String> candidates = new ArrayList<>();
        if (!sofficeConfigured.isEmpty()) {
            candidates.add(sofficeConfigured);
        }
        candidates.add("soffice");
        for (String common : commonSofficePaths()) {
            candidates.add(common);
        }
        for (String candidate : candidates) {
            Path exe = Paths.get(candidate);
            boolean configuredOrPath = candidate.contains("/") || candidate.contains("\\");
            if (configuredOrPath) {
                if (!Files.isExecutable(exe)) {
                    continue;
                }
                return candidate;
            }
            // PATH 上的名字：跑 --version 验证可执行（3s 超时）
            if (sofficeVersionOk(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static List<String> commonSofficePaths() {
        List<String> paths = new ArrayList<>();
        paths.add("/usr/bin/soffice");
        paths.add("/usr/local/bin/soffice");
        paths.add("/opt/libreoffice/program/soffice");
        paths.add("/snap/bin/libreoffice");
        String pf = "C:/Program Files/LibreOffice/program/soffice.exe";
        String pf86 = "C:/Program Files (x86)/LibreOffice/program/soffice.exe";
        paths.add(pf);
        paths.add(pf86);
        // macOS 惯例安装位
        paths.add("/Applications/LibreOffice.app/Contents/MacOS/soffice");
        return paths;
    }

    private static boolean sofficeVersionOk(String executable) {
        try {
            Process p = new ProcessBuilder(executable, "--version").start();
            if (!p.waitFor(3, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * soffice headless 转 PDF。独立临时目录 + 独立 UserInstallation profile（防并发争用
     * LibreOffice 配置）+ 宏禁用；120s 超时强杀进程树；失败翻译为人话 IllegalStateException。
     */
    public byte[] convertToPdf(Path file, String ext) {
        if (detectSoffice() == null) {
            throw new IllegalStateException("未检测到 LibreOffice，无法转换");
        }
        if (!sofficeSlots.tryAcquire()) {
            throw new IllegalStateException("文档转换繁忙，请稍后重试");
        }
        Path dir = null;
        Process process = null;
        try {
            dir = Files.createTempDirectory("himate-preview-");
            Path profile = dir.resolve("profile");
            Files.createDirectories(profile.resolve("user"));
            // 独立 profile：禁用宏 + 禁外部链接自动更新，不复用服务用户的 Office 配置
            Files.writeString(profile.resolve("user/registrymodifications.xcu"), """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <oor:items xmlns:oor="http://openoffice.org/2001/registry">
                    <item oor:path="/org.openoffice.Office.Common/Security/Scripting">
                      <prop oor:name="MacroSecurityLevel" oor:op="fuse"><value>3</value></prop>
                    </item>
                    <item oor:path="/org.openoffice.Office.Writer/Content/Update">
                      <prop oor:name="Link" oor:op="fuse"><value>2</value></prop>
                    </item>
                    </oor:items>
                    """);
            Path input = dir.resolve("document." + ext);
            Files.copy(file, input);
            ProcessBuilder builder = new ProcessBuilder(detectSoffice(),
                    "-env:UserInstallation=" + profile.toUri(),
                    "--headless", "--nologo", "--nodefault", "--norestore",
                    "--convert-to", "pdf", "--outdir", dir.toString(), input.toString())
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD);
            if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac")) {
                Path fonts = dir.resolve("fonts.conf");
                Files.writeString(fonts, "<fontconfig><dir>/System/Library/Fonts</dir>"
                        + "<dir>/System/Library/Fonts/Supplemental</dir><dir>/Library/Fonts</dir>"
                        + "<cachedir>" + dir.resolve("font-cache") + "</cachedir></fontconfig>");
                builder.environment().put("FONTCONFIG_FILE", fonts.toString());
            }
            process = builder.start();
            if (!process.waitFor(SOFFICE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("文档转换超时，请下载原文件查看");
            }
            Path output = dir.resolve("document.pdf");
            if (process.exitValue() != 0 || !Files.exists(output) || Files.size(output) == 0) {
                throw new IllegalStateException("文档无法转换，文件可能已加密或损坏");
            }
            if (Files.size(output) > 100L * 1024 * 1024) {
                throw new IllegalStateException("转换结果超过 100MB，请下载原文件查看");
            }
            return Files.readAllBytes(output);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("文档转换已中断");
        } catch (IOException e) {
            log.warn("soffice 转换失败: {}", file, e);
            throw new IllegalStateException("文档转换服务不可用，请下载原文件查看");
        } finally {
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                try {
                    process.waitFor(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (dir != null) {
                deleteRecursively(dir);
            }
            sofficeSlots.release();
        }
    }

    /** 临时目录递归删除（深序先删），失败仅告警——临时目录在系统 tmp 下，泄漏可容忍。 */
    private static void deleteRecursively(Path dir) {
        try (var paths = Files.walk(dir)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            log.warn("清理文档转换临时目录失败: {}", dir, e);
        }
    }

    // ------------------------------------------------------------------
    // 魔数预检：扩展名不能证明是文档（拒伪装文件）
    // ------------------------------------------------------------------

    /** docx/pptx/xlsx 查 zip 关键 entry；doc/ppt/xls 查 8 字节 OLE2 魔数。失败 → 人话异常。 */
    public void verifyOfficeMagic(Path file, String ext) {
        String kind = switch (ext) {
            case "docx" -> "word/document.xml";
            case "pptx" -> "ppt/presentation.xml";
            case "xlsx" -> "xl/workbook.xml";
            case "doc", "ppt", "xls" -> {
                verifyOle2Magic(file, ext);
                yield null;
            }
            default -> null;
        };
        if (kind == null) {
            return;
        }
        try (var zip = new java.util.zip.ZipFile(file.toFile())) {
            if (zip.getEntry(kind) == null) {
                throw new IOException("missing entry " + kind);
            }
        } catch (IOException e) {
            throw new IllegalStateException("文件损坏或不是有效的 " + ext + " 文件");
        }
    }

    private static void verifyOle2Magic(Path file, String ext) {
        byte[] ole2 = {(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1};
        try (var in = Files.newInputStream(file)) {
            if (!java.util.Arrays.equals(in.readNBytes(8), ole2)) {
                throw new IOException("not OLE2");
            }
        } catch (IOException e) {
            throw new IllegalStateException("文件损坏或不是有效的 " + ext + " 文件");
        }
    }

    // ------------------------------------------------------------------
    // LRU 缓存：键 path+mtime+size，容量 3 条 / 总 100MB（DESIGN §2）
    // ------------------------------------------------------------------

    /** 缓存负载：kind + 字节或 JSON 文本（xlsx 窗口续取键再加 from 维度）。
     *  fallback：ppt/doc 走结构化降级路线的原因（no-libreoffice / convert-failed），null 表示非降级。 */
    public record CachedBody(String type, byte[] bytes, String json, String contentType, String fallback) {
    }

    private static final int CACHE_MAX_ENTRIES = 3;
    private static final long CACHE_MAX_BYTES = 100L * 1024 * 1024;

    private final Map<String, CachedBody> cache = new LinkedHashMap<>(16, 0.75f, true);
    private long cacheBytes = 0;

    /** 取缓存（xlsx 的键含 from；ppt/doc/pdf 的键不含）。synchronized 保证 LRU 一致性。 */
    public CachedBody cached(String key) {
        synchronized (cache) {
            CachedBody hit = cache.get(key);
            return hit == null ? null : hit;
        }
    }

    public void cachePut(String key, CachedBody body) {
        long size = body.bytes != null ? body.bytes.length
                : body.json == null ? 0 : body.json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        synchronized (cache) {
            cache.put(key, body);
            cacheBytes += size;
            while (cache.size() > CACHE_MAX_ENTRIES || (cacheBytes > CACHE_MAX_BYTES && !cache.isEmpty())) {
                Map.Entry<String, CachedBody> eldest = cache.entrySet().iterator().next();
                CachedBody removed = eldest.getValue();
                cache.remove(eldest.getKey());
                cacheBytes -= removed.bytes != null ? removed.bytes.length
                        : removed.json == null ? 0
                        : removed.json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            }
        }
    }

    /** xlsx 窗口缓存键（from 是窗口维度，不同窗口独立条目） */
    public static String cacheKey(Path file, String scope, int from) {
        return cacheKey(file, scope) + ":from=" + from;
    }

    public static String cacheKey(Path file, String scope) {
        try {
            return file + ":" + Files.getLastModifiedTime(file).toMillis() + ":" + sizeOf(file) + ":" + scope;
        } catch (IOException e) {
            return file + ":" + scope;
        }
    }

    private static long sizeOf(Path file) throws IOException {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return 0;
        }
    }

    // ------------------------------------------------------------------
    // JSON 转义（与 FilePreviewController#jsonEscape 同款）
    // ------------------------------------------------------------------

    static String jsonEscape(String s) {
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
}
