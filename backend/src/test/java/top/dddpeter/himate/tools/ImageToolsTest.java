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
    void 白名单目录内的图片放行() throws Exception {
        Path allowedDir = Files.createTempDirectory("allowed-dir");
        Path img = allowedDir.resolve("shot.png");
        Files.write(img, new byte[1024]);
        ImageTools tools = new ImageTools(root, settingsWith(allowedDir));
        String out = tools.loadImage(img.toString());
        assertTrue(out.contains("存在"), out);
        assertTrue(out.contains("视觉直注"), out);
    }

    @Test
    void 白名单外的根外路径拒绝() throws Exception {
        Path outsideDir = Files.createTempDirectory("outside-plain");
        Path img = outsideDir.resolve("shot.png");
        Files.write(img, new byte[1024]);
        Path unrelated = Files.createTempDirectory("unrelated");
        ImageTools tools = new ImageTools(root, settingsWith(unrelated));
        assertTrue(tools.loadImage(img.toString()).contains("路径非法"));
    }

    /** 真实 ShellSettings 桩（显式 setDirs，避免依赖 yml 默认目录）。 */
    private ShellSettings settingsWith(Path... dirs) {
        ShellProperties props = new ShellProperties();
        props.setAllowed(true);
        ShellSettings settings = new ShellSettings(
                org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class),
                org.mockito.Mockito.mock(top.dddpeter.himate.db.ProjectStore.class),
                props,
                new StoragePathService(
                        org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class),
                        root.toString()));
        settings.setDirs(java.util.Arrays.stream(dirs).map(Path::toString).toList());
        return settings;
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
