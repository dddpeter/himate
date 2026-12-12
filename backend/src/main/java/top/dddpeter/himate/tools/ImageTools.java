package top.dddpeter.himate.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;

/**
 * 图片读取工具：把本地图片读成 base64 data URL 返回给模型。
 *
 * <p>与 picoclaw 的路线一致——用户上传的图片不再以 {@code ImageContent} 形式直接注入
 * UserMessage（该路线在 LangChain4j → 上游代理序列化链路中被压平为纯文本 base64，
 * 模型只看到数字串、看不到图），而是在 Content 里留 {@code [image:/abs/path]} 路径标签，
 * 模型按需调本工具把图片读成 data URL，工具结果作为后续 tool result 进入上下文——
 * 此时上游代理把它当 tool output 文本传递，模型自己决定怎么处理，规避了 UserMessage
 * ImageContent 序列化问题。
 *
 * <p>路径安全：只允许读取 FileStorageService 的存储根目录内的文件（防路径穿越）。
 * 文件类型防注入：只允许 image/* MIME，其他一律拒绝。
 *
 * <p>输出有界：返回的 data URL 受 {@link #MAX_DATA_URL_CHARS}（128KB，picoclaw 工具输出
 * 预算同口径）约束，超预算先缩放重编码——图片进的是上下文，无界即爆窗。
 *
 * <p>与 MediaTools.generateImage 不同：那个是模型主动生成图片（返回 URL），
 * 本工具是模型主动看用户/系统已有的图片（返回 data URL）。
 */
@Component
public class ImageTools {

    private static final Logger log = LoggerFactory.getLogger(ImageTools.class);

    /** 单张图片上限（与 HiMateService.MAX_IMAGE_BYTES 一致）。 */
    private static final long MAX_IMAGE_BYTES = 20L * 1024 * 1024;

    /**
     * 单张图片进上下文的 data URL 字符上限（≈128KB 原始字节）。对齐 picoclaw 的
     * {@code tools.DefaultToolOutputBytes = 128KB}：任何一条工具输出都不得无界进窗。
     *
     * <p>2026-12-12 事故实证：一张 2.25MB 的 PNG 以 {@code data:image/png;base64,...} 作为
     * 一条 tool result 进窗 = 56 万 token；同一回合两张即 167 万 token，直接把 524K 窗口
     * 的 agnes-3.0-flash 打爆（{@code ContextWindowExceededError}）。图片必须先压到预算内。
     */
    static final int MAX_DATA_URL_CHARS = 128 * 1024;

    /** 缩放后长边上限（视觉模型建议尺寸，像素再大只是白烧 token）。 */
    static final int MAX_EDGE_PX = 1568;

    /** 压缩时允许的最小长边：再小就看不清内容了，宁可直接报错让用户换图。 */
    private static final int MIN_EDGE_PX = 320;

    /** 路径安全校验用的存储根目录（注入时用 FileStorageService.getRootPath）。 */
    private final Path storageRoot;

    public ImageTools(FileStorageService storageService) {
        this.storageRoot = Path.of(storageService.getRootPath()).toAbsolutePath().normalize();
    }

    /**
     * 读取本地图片并返回 base64 data URL。
     * 路径通常来自用户消息里的 [image:/abs/path] 标签（模型看到标签按需调本工具）。
     *
     * @param imagePath 图片绝对路径
     * @return data URL（如 {@code data:image/png;base64,iVBOR...}），或错误提示文字
     */
    @Tool("读取本地图片并返回 base64 编码的 data URL。当用户消息里出现 [image:/path/to/file.jpg] 这类标签时，需要看图就调这个工具；不需要看图时忽略标签即可。")
    public String loadImage(
            @P("图片绝对路径，通常来自消息里的 [image:/path] 标签") String imagePath) {
        if (imagePath == null || imagePath.isBlank()) {
            return "loadImage: 路径不能为空";
        }
        try {
            Path path = Path.of(imagePath).toAbsolutePath().normalize();

            // 路径安全校验：必须在存储根目录内（防 ../../etc/passwd 穿越）
            if (!path.startsWith(storageRoot)) {
                log.warn("loadImage 路径越界: {} 不在存储根 {} 内", path, storageRoot);
                return "loadImage: 路径非法（不在允许的存储目录内）";
            }

            if (!Files.exists(path)) {
                return "loadImage: 文件不存在：" + path;
            }
            long size = Files.size(path);
            if (size == 0) {
                return "loadImage: 文件为空";
            }
            if (size > MAX_IMAGE_BYTES) {
                return "loadImage: 文件过大（" + (size / 1024 / 1024)
                        + "MB），上限 20MB";
            }

            byte[] bytes = Files.readAllBytes(path);
            // MIME 嗅探：防伪装扩展名（attachment.jpg 实际是 .exe）
            String mime = top.dddpeter.himate.channel.AttachmentMime.sniff(bytes);
            if (mime == null || mime.isBlank() || !mime.startsWith("image/")) {
                // 嗅探不到或非 image 类型，拒读
                String guessed = FileTypeDetector.imageMimeType(path.getFileName().toString());
                if (guessed == null || !guessed.startsWith("image/")) {
                    return "loadImage: 文件不是有效图片（MIME=" + mime + "）";
                }
                mime = guessed;
            }

            // 预算内直接内联原图；超出则缩放重编码，绝不让 base64 原图无界进上下文
            String dataUrl = toDataUrl(bytes, mime, MAX_DATA_URL_CHARS);
            if (dataUrl == null) {
                return "loadImage: 图片过大且无法压缩进上下文预算（原图 " + (size / 1024) + "KB），"
                        + "请压缩或缩小后重新上传";
            }
            log.debug("loadImage OK: path={} mime={} size={}b dataUrlChars={}",
                    path, mime, size, dataUrl.length());
            return dataUrl;
        } catch (IOException e) {
            log.warn("loadImage 失败: {} - {}", imagePath, e.getMessage());
            return "loadImage: 读取失败 - " + e.getMessage();
        }
    }

    /**
     * 图片字节 → 预算内 data URL（跨包入口：HiMateService 的 visionPassthrough 直注路线复用）。
     *
     * <p>直注 {@code ImageContent} 与 loadImage 工具输出同受 {@link #MAX_DATA_URL_CHARS} 预算约束——
     * 图片无论以哪条路线进上下文都不得无界（2026-12-12 爆窗事故口径）。
     *
     * @return 预算内 data URL；图片无法解码且超预算时返回 null
     */
    public static String dataUrlWithinBudget(byte[] bytes, String mime) {
        return toDataUrl(bytes, mime, MAX_DATA_URL_CHARS);
    }

    /**
     * 图片字节 → data URL；超出字符预算时按「长边上限 → 逐级缩小重编码 JPEG」压到预算内。
     *
     * @param maxChars data URL 字符上限（≈每 4 字符 1 token）
     * @return 预算内 data URL；图片无法解码（如 ImageIO 不支持的 WebP）且超预算时返回 null
     */
    static String toDataUrl(byte[] bytes, String mime, int maxChars) {
        String original = "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes);
        if (original.length() <= maxChars) {
            return original;
        }
        BufferedImage src;
        try {
            src = ImageIO.read(new ByteArrayInputStream(bytes));
        } catch (IOException e) {
            return null;
        }
        if (src == null) {
            return null;
        }
        int edge = Math.min(MAX_EDGE_PX, Math.max(src.getWidth(), src.getHeight()));
        while (edge >= MIN_EDGE_PX) {
            BufferedImage scaled = scaleTo(src, edge);
            // 先降质量再降分辨率：同等体积下分辨率对视觉模型更重要
            for (float quality : JPEG_QUALITIES) {
                byte[] jpeg = encodeJpeg(scaled, quality);
                if (jpeg != null) {
                    String url = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpeg);
                    if (url.length() <= maxChars) {
                        return url;
                    }
                }
            }
            edge = edge * 3 / 4;
        }
        return null;
    }

    /** JPEG 质量档：逐档下探，仍超预算才缩分辨率。 */
    private static final float[] JPEG_QUALITIES = {0.8f, 0.65f, 0.5f};

    /** 等比缩放到长边 maxEdge；透明区铺白底（PNG → JPEG 不变黑块）。 */
    private static BufferedImage scaleTo(BufferedImage src, int maxEdge) {
        int w = src.getWidth();
        int h = src.getHeight();
        double ratio = Math.min(1.0, (double) maxEdge / Math.max(w, h));
        int tw = Math.max(1, (int) Math.round(w * ratio));
        int th = Math.max(1, (int) Math.round(h * ratio));
        BufferedImage dst = new BufferedImage(tw, th, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, tw, th);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(src, 0, 0, tw, th, null);
        } finally {
            g.dispose();
        }
        return dst;
    }

    private static byte[] encodeJpeg(BufferedImage image, float quality) {
        java.util.Iterator<javax.imageio.ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            return null;
        }
        javax.imageio.ImageWriter writer = writers.next();
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            javax.imageio.stream.ImageOutputStream ios = ImageIO.createImageOutputStream(out);
            if (ios == null) {
                return null;
            }
            try (ios) {
                writer.setOutput(ios);
                javax.imageio.ImageWriteParam param = writer.getDefaultWriteParam();
                param.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(quality);
                writer.write(null, new javax.imageio.IIOImage(image, null, null), param);
                ios.flush();
            }
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        } finally {
            writer.dispose();
        }
    }
}
