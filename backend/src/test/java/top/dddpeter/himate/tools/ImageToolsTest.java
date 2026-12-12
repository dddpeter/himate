package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * ImageTools 单测：data URL 无预算截断（2026-12-12 飞书图片压半截事故——
 * chars 估算驱动的错误封装已全删；爆窗兜底由上层真实用量锚点 + 占位降级接管）。
 */
class ImageToolsTest {

    @Test
    void 合法图片原样内联为dataUrl() {
        byte[] png = new byte[] {(byte) 0x89, 'P', 'N', 'G', (byte) 0x00, (byte) 0x00};
        String url = ImageTools.dataUrlOf(png, "image/png");
        assertEquals("data:image/png;base64," + Base64.getEncoder().encodeToString(png), url);
    }

    @Test
    void null输入安全返回() {
        assertNull(ImageTools.dataUrlOf(null, "image/png"));
        assertNull(ImageTools.dataUrlOf(new byte[0], null));
    }

    @Test
    void mime原样带入dataUrl头() {
        byte[] bytes = new byte[] {0x01, 0x02};
        String url = ImageTools.dataUrlOf(bytes, "image/webp");
        assertEquals("data:image/webp;base64," + Base64.getEncoder().encodeToString(bytes), url);
    }
}
