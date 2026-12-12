package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ImageScale 单测：图像域缩放（pi processImage 口径）——触发条件是图像像素/字节等
 * provider 事实域，不是 chars/token 估算。图片走 ImageContent 多模态直注
 * （2026-12-12 行为探针实证 agnes 不压平、vision 计价），loadImage base64 文本工具已废。
 */
class ImageScaleTest {

    /** 生成指定尺寸的纯色图（默认 PNG 编码）。 */
    private static byte[] renderPng(int w, int h) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int x = 0; x < w; x++) {
            for (int y = 0; y < h; y++) {
                img.setRGB(x, y, ((x * 7 + y * 13) % 256) << 16);
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    @Test
    void 限内图片原样返回不碰字节() throws Exception {
        byte[] png = renderPng(100, 80);
        ImageScale.Scaled s = ImageScale.scaleIfNeeded(png, "image/png");
        assertEquals("image/png", s.mime());
        assertTrue(s.bytes().length > 0);
        // 不触发缩放时应原样返回同一数组
        assertEquals(png.length, s.bytes().length);
    }

    @Test
    void 超长边等比缩小到2000px() throws Exception {
        byte[] png = renderPng(4000, 1000);   // 长边 4000
        ImageScale.Scaled s = ImageScale.scaleIfNeeded(png, "image/png");
        BufferedImage decoded = ImageIO.read(new java.io.ByteArrayInputStream(s.bytes()));
        assertNotNull(decoded);
        assertEquals(2000, Math.max(decoded.getWidth(), decoded.getHeight()));
        // 等比：短边 500
        assertEquals(500, Math.min(decoded.getWidth(), decoded.getHeight()));
    }

    @Test
    void 解码失败omission原样返回() {
        byte[] garbage = new byte[] {0x00, 0x01, 0x02, 0x03};
        ImageScale.Scaled s = ImageScale.scaleIfNeeded(garbage, "image/png");
        assertEquals("image/png", s.mime());
        assertEquals(garbage.length, s.bytes().length);
    }
}
