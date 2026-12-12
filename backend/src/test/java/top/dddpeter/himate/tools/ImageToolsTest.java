package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ImageTools 单测：loadImage 诚实拒绝路线（2026-12-12 双网关对照探针裁定——
 * 工具结果仅纯文本，图片 base64 作文本计价必爆窗：agnes 62.7 万 token / 601KB 铁证；
 * 看图唯一通道是 visionPassthrough=1 的 UserMessage 直注）。
 */
class ImageToolsTest {

    @TempDir
    Path root;

    private ImageTools newTools() {
        return new ImageTools(root);
    }

    @Test
    void 存在的图片返回诚实拒绝且不含任何图片字节() throws Exception {
        byte[] fakeJpg = new byte[2048];
        Path img = root.resolve("a.jpg");
        Files.write(img, fakeJpg);

        String out = newTools().loadImage(img.toString());
        assertTrue(out.contains("存在"), out);
        assertTrue(out.contains("视觉直注"), out);
        // 拒绝文案必须短：不含 base64/data URL/任何大段数据
        assertFalse(out.contains("base64"), out);
        assertFalse(out.contains("data:"), out);
        assertTrue(out.length() < 500, "拒绝文案应短小: len=" + out.length());
    }

    @Test
    void 存储根之外的路径拒绝() throws Exception {
        Path outside = Files.createTempDirectory("outside-root").resolve("x.jpg");
        String out = newTools().loadImage(outside.toString());
        assertTrue(out.contains("路径非法"), out);
    }

    @Test
    void 不存在的文件如实告知() {
        String out = newTools().loadImage(root.resolve("nope.jpg").toString());
        assertTrue(out.contains("不存在"), out);
    }

    @Test
    void 空路径兜底() {
        assertTrue(newTools().loadImage(" ").contains("路径不能为空"));
        assertTrue(newTools().loadImage(null).contains("路径不能为空"));
    }
}
