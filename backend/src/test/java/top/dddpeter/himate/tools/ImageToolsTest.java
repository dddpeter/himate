package top.dddpeter.himate.tools;

import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import top.dddpeter.himate.config.AgentTuningSettings;
import top.dddpeter.himate.config.ModelFactory;
import top.dddpeter.himate.model.ModelProfile;
import top.dddpeter.himate.service.ModelProfileCatalog;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ImageTools 单测：loadImage 真读图路线（图片字节只进视觉模型那一次请求，
 * 工具结果只回文字描述——图片字节永不走文本通道，2026-12-12 双网关对照探针实证：
 * agnes 把 601KB 图的 base64 计 62.7 万 token 直接超窗）。
 */
class ImageToolsTest {

    @TempDir
    Path root;

    private ImageTools newTools() {
        return new ImageTools(root);
    }

    @Test
    void 未接入视觉模型时如实告知无法读图() throws Exception {
        Path img = root.resolve("a.jpg");
        Files.write(img, new byte[2048]);

        String out = newTools().loadImage(img.toString(), null, null);
        assertTrue(out.contains("无法读图"), out);
        // 拒绝文案必须短：不含 base64/data URL/任何大段数据
        assertFalse(out.contains("base64"), out);
        assertFalse(out.contains("data:"), out);
        assertTrue(out.length() < 500, "拒绝文案应短小: len=" + out.length());
    }

    @Test
    void 存储根之外的路径拒绝() throws Exception {
        Path outside = Files.createTempDirectory("outside-root").resolve("x.jpg");
        String out = newTools().loadImage(outside.toString(), null, null);
        assertTrue(out.contains("路径非法"), out);
    }

    @Test
    void 白名单目录内的图片放行() throws Exception {
        Path allowedDir = Files.createTempDirectory("allowed-dir");
        Path img = allowedDir.resolve("shot.png");
        Files.write(img, new byte[1024]);
        ImageTools tools = new ImageTools(root, settingsWith(allowedDir));
        String out = tools.loadImage(img.toString(), null, null);
        assertTrue(out.contains("无法读图"), out);
    }

    @Test
    void 白名单外的根外路径拒绝() throws Exception {
        Path outsideDir = Files.createTempDirectory("outside-plain");
        Path img = outsideDir.resolve("shot.png");
        Files.write(img, new byte[1024]);
        Path unrelated = Files.createTempDirectory("unrelated");
        ImageTools tools = new ImageTools(root, settingsWith(unrelated));
        assertTrue(tools.loadImage(img.toString(), null, null).contains("路径非法"));
    }

    @Test
    void 不存在的文件如实告知() {
        String out = newTools().loadImage(root.resolve("nope.jpg").toString(), null, null);
        assertTrue(out.contains("不存在"), out);
    }

    @Test
    void 空路径兜底() {
        assertTrue(newTools().loadImage(" ", null, null).contains("路径不能为空"));
        assertTrue(newTools().loadImage(null, null, null).contains("路径不能为空"));
    }

    // ==================== 真读图 ====================

    @Test
    void 读图请求携带图片内容并返回文字描述() throws Exception {
        Path img = root.resolve("shot.png");
        Files.write(img, new byte[1024]);
        ChatModel model = mock(ChatModel.class);
        when(model.chat(any(ChatRequest.class))).thenReturn(
                ChatResponse.builder().aiMessage(dev.langchain4j.data.message.AiMessage.from("一只猫")).build());
        ImageTools tools = toolsWithVision(model, profile(true));

        String out = tools.loadImage(img.toString(), "图里有什么", null);

        assertEquals("一只猫", out);
        ArgumentCaptor<ChatRequest> captor = ArgumentCaptor.forClass(ChatRequest.class);
        verify(model).chat(captor.capture());
        List<dev.langchain4j.data.message.ChatMessage> messages = captor.getValue().messages();
        boolean hasImage = messages.stream()
                .flatMap(m -> m instanceof dev.langchain4j.data.message.UserMessage um ? um.contents().stream() : java.util.stream.Stream.empty())
                .anyMatch(c -> c instanceof ImageContent);
        assertTrue(hasImage, "读图请求必须携带 ImageContent");
    }

    @Test
    void 档案明确不支持视觉时不调模型() throws Exception {
        Path img = root.resolve("shot.png");
        Files.write(img, new byte[1024]);
        ChatModel model = mock(ChatModel.class);
        ImageTools tools = toolsWithVision(model, profile(false));

        String out = tools.loadImage(img.toString(), null, null);
        assertTrue(out.contains("不支持图片输入"), out);
        verify(model, org.mockito.Mockito.never()).chat(any(ChatRequest.class));
    }

    @Test
    void 模型异常转短文案不含堆栈() throws Exception {
        Path img = root.resolve("shot.png");
        Files.write(img, new byte[1024]);
        ChatModel model = mock(ChatModel.class);
        when(model.chat(any(ChatRequest.class))).thenThrow(new RuntimeException("boom-at-upstream"));
        ImageTools tools = toolsWithVision(model, profile(true));

        String out = tools.loadImage(img.toString(), null, null);
        assertTrue(out.contains("读图失败"), out);
        assertFalse(out.contains("RuntimeException"), out);
        assertTrue(out.length() < 500, "失败文案应短小: len=" + out.length());
    }

    @Test
    void 设置指定的视觉档案优先于会话档案() throws Exception {
        Path img = root.resolve("shot.png");
        Files.write(img, new byte[1024]);
        ChatModel model = mock(ChatModel.class);
        when(model.chat(any(ChatRequest.class))).thenReturn(
                ChatResponse.builder().aiMessage(dev.langchain4j.data.message.AiMessage.from("ok")).build());
        AgentTuningSettings tuning = mock(AgentTuningSettings.class);
        when(tuning.visionProfileIdOrDefault()).thenReturn("vision-1");
        ModelProfileCatalog catalog = mock(ModelProfileCatalog.class);
        when(catalog.findById("vision-1")).thenReturn(profile(true));
        ModelFactory factory = mock(ModelFactory.class);
        when(factory.chatModelOf(any(ModelProfile.class), any())).thenReturn(model);
        ImageTools tools = new ImageTools(root, null, tuning, catalog, factory, null);

        assertEquals("ok", tools.loadImage(img.toString(), null, null));
    }

    /** 视觉档案：vision 标志可切换。 */
    private ModelProfile profile(boolean vision) {
        ModelProfile p = new ModelProfile();
        p.setId("p1");
        p.setName("视觉档");
        p.setVision(vision);
        return p;
    }

    /** 装配带视觉依赖的工具（会话档案回退不可用时靠设置项指定档案）。 */
    private ImageTools toolsWithVision(ChatModel model, ModelProfile profile) {
        AgentTuningSettings tuning = mock(AgentTuningSettings.class);
        when(tuning.visionProfileIdOrDefault()).thenReturn("vision-1");
        ModelProfileCatalog catalog = mock(ModelProfileCatalog.class);
        when(catalog.findById("vision-1")).thenReturn(profile);
        ModelFactory factory = mock(ModelFactory.class);
        when(factory.chatModelOf(any(ModelProfile.class), any())).thenReturn(model);
        return new ImageTools(root, null, tuning, catalog, factory, null);
    }

    /** 真实 ShellSettings 桩（显式 setDirs，避免依赖 yml 默认目录）。 */
    private ShellSettings settingsWith(Path... dirs) {
        ShellProperties props = new ShellProperties();
        props.setAllowed(true);
        ShellSettings settings = new ShellSettings(
                mock(top.dddpeter.himate.db.SessionMetaStore.class),
                mock(top.dddpeter.himate.db.ProjectStore.class),
                props,
                new StoragePathService(
                        mock(top.dddpeter.himate.db.SessionMetaStore.class),
                        root.toString()));
        settings.setDirs(java.util.Arrays.stream(dirs).map(Path::toString).toList());
        return settings;
    }
}
