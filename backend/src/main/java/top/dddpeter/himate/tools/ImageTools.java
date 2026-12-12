package top.dddpeter.himate.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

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
 * <p>输出无界：不再按 chars 估算截断——估算驱动的半截 base64 是错误封装（2026-12-12 飞书
 * 图片压成半截，模型拿到垃圾数据）。爆窗兜底由上层真实用量锚点 + 占位降级 + provider
 * 400 overflow 恢复链路接管（同 OutboundBudgetTrimmer 删除口径：估算不可信，真实用量才信）。
 * 文件级硬限 {@link #MAX_IMAGE_BYTES}（20MB）挡恶意上传超大文件，不是 chars 估算。
 *
 * <p>与 MediaTools.generateImage 不同：那个是模型主动生成图片（返回 URL），
 * 本工具是模型主动看用户/系统已有的图片（返回 data URL）。
 */
@Component
public class ImageTools {

    private static final Logger log = LoggerFactory.getLogger(ImageTools.class);

    /** 单张图片文件大小上限（与 HiMateService.MAX_IMAGE_BYTES 一致）——纯文件级硬限，防恶意上传。 */
    private static final long MAX_IMAGE_BYTES = 20L * 1024 * 1024;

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

            String dataUrl = "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes);
            log.debug("loadImage OK: path={} mime={} size={}b dataUrlChars={}",
                    path, mime, size, dataUrl.length());
            return dataUrl;
        } catch (IOException e) {
            log.warn("loadImage 失败: {} - {}", imagePath, e.getMessage());
            return "loadImage: 读取失败 - " + e.getMessage();
        }
    }

    /**
     * 图片字节 → data URL（跨包入口：HiMateService 的 visionPassthrough 直注路线复用）。
     * 无 chars 估算截断——真实用量锚点 + 占位降级 + provider overflow 接管爆窗兜底。
     *
     * @return data URL；传入 null 时返回 null
     */
    public static String dataUrlOf(byte[] bytes, String mime) {
        if (bytes == null || mime == null || mime.isBlank()) {
            return null;
        }
        return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(bytes);
    }
}
