package top.dddpeter.himate.tools;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 图片进上下文前的图像域缩放（pi processImage 同口径，packages/coding-agent/src/utils/image-process.ts）。
 *
 * <p>图片以多模态 ImageContent 直注 UserMessage（vision 计价，2026-12-12 行为探针实证 agnes
 * 不压平、8x8 图 64 image token），缩放触发条件是 <b>图像像素尺寸 / 文件字节</b> 等 provider
 * 事实域——不是 chars/token 估算。provider 对单图有像素上限（长边超大图部分网关直接 400），
 * 进上下文前归一到安全尺寸。
 *
 * <p>失败 omission（pi 口径）：解码失败（损坏/不支持的格式域）原样返回，由 provider 决定
 * 接不接受，不在本地猜。
 */
public final class ImageScale {

    /** 长边上限：超过则等比缩小（Anthropic 1568px / 多数 vision 模型 2K 量级的公共安全值）。 */
    static final int MAX_EDGE_PX = 2000;
    /** 文件字节上限：超过则重编码压缩（20MB 硬限之前的一道 provider 友好压缩）。 */
    static final long SOFT_MAX_BYTES = 5L * 1024 * 1024;
    /** JPEG 重编码质量档（递减，压进 SOFT_MAX_BYTES 为止）。 */
    private static final float[] JPEG_QUALITIES = {0.85f, 0.7f, 0.5f};

    private ImageScale() {
    }

    /** 缩放结果：字节 + 最终 MIME（重编码后可能从 png 变 jpeg）。 */
    public record Scaled(byte[] bytes, String mime) {
    }

    /**
     * 按图像域事实缩放：长边 &gt;{@value MAX_EDGE_PX}px 等比缩小；字节 &gt;{@value SOFT_MAX_BYTES}
     * 重编码 JPEG 质量递减。都在限内则原样返回（不碰字节）。
     *
     * @param bytes 原图字节
     * @param mime  原图 MIME（嗅探所得）
     * @return 可能缩放/重编码后的字节与 MIME；解码失败时原样返回（omission）
     */
    public static Scaled scaleIfNeeded(byte[] bytes, String mime) {
        BufferedImage image = decode(bytes);
        if (image == null) {
            return new Scaled(bytes, mime);   // omission：解码失败原样返回
        }
        byte[] current = bytes;
        String currentMime = mime;

        // 1. 长边超限 → 等比缩小
        int edge = Math.max(image.getWidth(), image.getHeight());
        if (edge > MAX_EDGE_PX) {
            double ratio = (double) MAX_EDGE_PX / edge;
            int w = Math.max(1, (int) Math.round(image.getWidth() * ratio));
            int h = Math.max(1, (int) Math.round(image.getHeight() * ratio));
            BufferedImage scaled = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D g = scaled.createGraphics();
            g.drawImage(image, 0, 0, w, h, null);
            g.dispose();
            byte[] encoded = encodeJpeg(scaled, JPEG_QUALITIES[0]);
            if (encoded != null) {
                current = encoded;
                currentMime = "image/jpeg";
                image = scaled;
            }
        }

        // 2. 字节超限 → JPEG 质量递减重编码
        if (current.length > SOFT_MAX_BYTES) {
            for (float quality : JPEG_QUALITIES) {
                byte[] encoded = encodeJpeg(asBufferedImage(current), quality);
                if (encoded != null && encoded.length <= SOFT_MAX_BYTES) {
                    return new Scaled(encoded, "image/jpeg");
                }
            }
            // 全档压不进：返回最小档（provider 20MB 硬限兜底在调用方）
        }
        return new Scaled(current, currentMime);
    }

    private static BufferedImage decode(byte[] bytes) {
        try {
            return ImageIO.read(new java.io.ByteArrayInputStream(bytes));
        } catch (Exception e) {
            return null;
        }
    }

    private static BufferedImage asBufferedImage(byte[] bytes) {
        BufferedImage decoded = decode(bytes);
        return decoded != null ? decoded : new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
    }

    /** JPEG 编码（无 ImageWriter 时返回 null）。 */
    private static byte[] encodeJpeg(BufferedImage image, float quality) {
        try {
            var writer = ImageIO.getImageWritersByFormatName("jpg").next();
            var params = writer.getDefaultWriteParam();
            params.setCompressionMode(javax.imageio.ImageWriteParam.MODE_EXPLICIT);
            params.setCompressionQuality(quality);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (var output = ImageIO.createImageOutputStream(out)) {
                writer.setOutput(output);
                writer.write(null, new javax.imageio.IIOImage(image, null, null), params);
                writer.dispose();
            }
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    /** 便捷入口：从文件读字节并缩放（供 HiMateService.imageContentOf 调用）。 */
    public static Scaled fromFile(Path path, String mime) throws IOException {
        return scaleIfNeeded(Files.readAllBytes(path), mime);
    }

    /** 图片单次输入上限（多数视觉模型的硬限制在 20MB 量级）。 */
    public static final long MAX_IMAGE_BYTES = 20L * 1024 * 1024;

    /**
     * 把本地图片读成 {@code ImageContent}（字节 + MIME）：20MB 上限 + magic bytes 嗅探 + 图像域缩放。
     *
     * <p>共享口径（HiMateService 直注链路与 loadImage 工具读图同款），避免两条路缩放/上限不一致。
     *
     * @param path 本地图片路径
     * @return 多模态 ImageContent
     * @throws IllegalArgumentException 超过大小上限或读取失败
     */
    public static dev.langchain4j.data.message.ImageContent imageContentOf(Path path) {
        try {
            long size = Files.size(path);
            if (size > MAX_IMAGE_BYTES) {
                throw new IllegalArgumentException("图片过大（" + (size / 1024 / 1024)
                        + "MB），请压缩到 20MB 以内再上传");
            }
            byte[] bytes = Files.readAllBytes(path);
            // MIME 嗅探优先：按 magic bytes 判定真实类型，嗅探不出才回退文件名
            String mime = top.dddpeter.himate.channel.AttachmentMime.sniff(bytes);
            if (mime == null || mime.isBlank()) {
                mime = top.dddpeter.himate.tools.FileTypeDetector.imageMimeType(path.getFileName().toString());
            }
            Scaled scaled = scaleIfNeeded(bytes, mime);
            dev.langchain4j.data.image.Image image = dev.langchain4j.data.image.Image.builder()
                    .base64Data(java.util.Base64.getEncoder().encodeToString(scaled.bytes()))
                    .mimeType(scaled.mime())
                    .build();
            return dev.langchain4j.data.message.ImageContent.from(image);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("图片读取失败：" + e.getMessage());
        }
    }
}
