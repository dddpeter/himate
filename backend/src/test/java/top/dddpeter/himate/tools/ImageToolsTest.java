package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ImageTools 单测：data URL 进上下文预算（2026-12-12 事故——2.25MB base64 原图直接进窗
 * ≈56 万 token 打爆 524K 窗口）。
 */
class ImageToolsTest {

    /** 随机噪声图：PNG 压不动，体积接近原始像素，用来模拟用户上传的大图。 */
    private static byte[] noisyPng(int size) throws IOException {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_RGB);
        Random random = new Random(42);
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                img.setRGB(x, y, random.nextInt(0xFFFFFF));
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(img, "png", out));
        return out.toByteArray();
    }

    @Test
    void 预算内的小图原样内联不重编码() {
        byte[] png = new byte[] {(byte) 0x89, 'P', 'N', 'G'};

        String url = ImageTools.toDataUrl(png, "image/png", ImageTools.MAX_DATA_URL_CHARS);

        assertEquals("data:image/png;base64," + Base64.getEncoder().encodeToString(png), url);
    }

    @Test
    void 超大图缩放重编码进预算且仍是可解码图片() throws IOException {
        byte[] png = noisyPng(1200);
        String original = "data:image/png;base64," + Base64.getEncoder().encodeToString(png);
        int budget = 64 * 1024;
        assertTrue(original.length() > budget, "测试图必须超出预算: " + original.length());

        String url = ImageTools.toDataUrl(png, "image/png", budget);

        assertNotNull(url, "可解码的大图必须能压缩进预算");
        assertTrue(url.length() <= budget, "压缩后仍超预算: " + url.length());
        assertTrue(url.startsWith("data:image/jpeg;base64,"), "重编码统一走 JPEG: " + url.substring(0, 30));
        byte[] decoded = Base64.getDecoder().decode(url.substring("data:image/jpeg;base64,".length()));
        BufferedImage back = ImageIO.read(new ByteArrayInputStream(decoded));
        assertNotNull(back, "压缩结果必须是可解码图片");
        assertTrue(back.getWidth() <= ImageTools.MAX_EDGE_PX, "长边不得超过上限");
    }

    @Test
    void 无法解码且超预算的图片返回null由调用方报错() {
        byte[] notAnImage = "RIFF____WEBP".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

        assertNull(ImageTools.toDataUrl(notAnImage, "image/webp", 4),
                "ImageIO 解不了的格式不能把原 base64 直接塞进上下文");
    }

    @Test
    void 超预算上限常量与picoclaw工具输出预算同口径() {
        assertEquals(128 * 1024, ImageTools.MAX_DATA_URL_CHARS);
    }
}
