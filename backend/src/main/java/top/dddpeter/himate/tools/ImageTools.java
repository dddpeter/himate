package top.dddpeter.himate.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import dev.langchain4j.model.chat.ChatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 图片查看工具：用视觉模型读图，返回<b>文字描述</b>。
 *
 * <p>铁律不变：图片字节永远不走工具结果（工具结果仅纯文本，base64 按文本计价——2026-12-12
 * 双网关对照探针实证，601KB 图的 base64 在 agnes 被计 62.7 万 token 直接超窗）。
 * 本工具的做法是：图片字节只进<b>视觉模型那一次请求</b>（ImageContent，vision 计价），
 * 回给模型的是模型写出的文字描述。
 *
 * <p>视觉模型取值顺序：设置里指定的「图片识别模型」档案 → 当前会话生效的模型档案 →
 * 都没有则如实告知无法读图（引导去设置里指定）。
 *
 * <p>路径安全：存储根内放行（上传产物）；根外绝对路径按 {@link ShellSettings}
 * 允许目录白名单校验（与 readFile/parseDocument 同一套口径），白名单外拒绝。
 */
@Component
public class ImageTools {

    private static final Logger log = LoggerFactory.getLogger(ImageTools.class);

    /** 工具结果文字上限：描述过长对后续推理无益，且白占上下文。 */
    private static final int MAX_DESC_CHARS = 2000;

    /** 路径安全校验用的存储根目录（注入时用 FileStorageService.getRootPath）。 */
    private final Path storageRoot;

    /** 允许目录白名单（与 readFile/parseDocument 同口径的根外路径判定）。 */
    private final ShellSettings shellSettings;

    /** 读图模型配置（设置里指定的视觉档案；空 = 跟随当前会话模型）。 */
    private final top.dddpeter.himate.config.AgentTuningSettings tuningSettings;

    /** 模型档案目录（按 id 取档案）。 */
    private final top.dddpeter.himate.service.ModelProfileCatalog profileCatalog;

    /** 按档案构建同步模型。 */
    private final top.dddpeter.himate.config.ModelFactory modelFactory;

    /** 会话→档案解析（懒取：AssistantRegistry 依赖本工具，直接注入会成环）。 */
    private final ObjectProvider<top.dddpeter.himate.service.AssistantRegistry> registryProvider;

    @Autowired
    public ImageTools(FileStorageService storageService,
                      ShellSettings shellSettings,
                      top.dddpeter.himate.config.AgentTuningSettings tuningSettings,
                      top.dddpeter.himate.service.ModelProfileCatalog profileCatalog,
                      top.dddpeter.himate.config.ModelFactory modelFactory,
                      ObjectProvider<top.dddpeter.himate.service.AssistantRegistry> registryProvider) {
        this(Path.of(storageService.getRootPath()).toAbsolutePath().normalize(), shellSettings,
                tuningSettings, profileCatalog, modelFactory, registryProvider);
    }

    /** 测试用：直接指定存储根（白名单外路径一律拒绝）。 */
    ImageTools(Path storageRoot) {
        this(storageRoot, null, null, null, null, null);
    }

    ImageTools(Path storageRoot, ShellSettings shellSettings) {
        this(storageRoot, shellSettings, null, null, null, null);
    }

    ImageTools(Path storageRoot,
               ShellSettings shellSettings,
               top.dddpeter.himate.config.AgentTuningSettings tuningSettings,
               top.dddpeter.himate.service.ModelProfileCatalog profileCatalog,
               top.dddpeter.himate.config.ModelFactory modelFactory,
               ObjectProvider<top.dddpeter.himate.service.AssistantRegistry> registryProvider) {
        this.storageRoot = storageRoot;
        this.shellSettings = shellSettings;
        this.tuningSettings = tuningSettings;
        this.profileCatalog = profileCatalog;
        this.modelFactory = modelFactory;
        this.registryProvider = registryProvider;
    }

    @Tool("用视觉模型查看本地图片，返回图片内容的文字描述（不返回图片字节）。"
            + "消息里出现 [image:/path] 标签时调用本工具查看画面内容，"
            + "不要凭空猜测图片里有什么；question 可指定你想从图中找什么（如「图里的报错文字」）。")
    public String loadImage(
            @P(value = "图片绝对路径，通常来自消息里的 [image:/path] 标签", name = "image_path") String imagePath,
            @P(value = "想从图中了解什么，可留空", name = "question", required = false) String question,
            @ToolMemoryId Object memoryId) {
        if (imagePath == null || imagePath.isBlank()) {
            return "loadImage: 路径不能为空";
        }
        // 停止检查（真停止）：读图含一次模型往返，入口拦一次
        StopCheck.throwIfStopped(memoryId);
        Path path;
        try {
            path = Path.of(imagePath).toAbsolutePath().normalize();
        } catch (RuntimeException e) {
            return "loadImage: 路径解析失败";
        }
        if (!isAllowed(path)) {
            log.warn("loadImage 路径越界: {} 不在存储根 {} 内，也不在允许目录白名单内", path, storageRoot);
            return "loadImage: 路径非法（不在存储根或允许目录内）";
        }
        if (!Files.exists(path)) {
            return "loadImage: 文件不存在：" + path;
        }
        if (modelFactory == null || profileCatalog == null || tuningSettings == null) {
            return "loadImage: 图片 " + path.getFileName() + " 存在，但当前环境未接入视觉模型，无法读图。";
        }
        top.dddpeter.himate.model.ModelProfile profile = resolveVisionProfile(memoryId);
        if (profile == null) {
            return "loadImage: 图片 " + path.getFileName() + " 存在，但找不到可用的视觉模型："
                    + "请在「设置 → 运行环境 → 图片识别模型」指定一个支持视觉的模型档案。";
        }
        if (!profile.visionEnabled()) {
            return "loadImage: 模型档案「" + profile.getName() + "」不支持图片输入，无法读图。"
                    + "请在「设置 → 运行环境 → 图片识别模型」换一个支持视觉的档案。";
        }
        dev.langchain4j.data.message.ImageContent image;
        try {
            image = ImageScale.imageContentOf(path);
        } catch (IllegalArgumentException e) {
            return "loadImage: " + e.getMessage();
        }
        try {
            ChatModel model = modelFactory.chatModelOf(profile, "none");
            String prompt = question == null || question.isBlank()
                    ? "请详细描述这张图片的内容。"
                    : "请描述这张图片的内容，并重点回答：" + question.strip();
            var userMessage = dev.langchain4j.data.message.UserMessage.from(List.of(
                    dev.langchain4j.data.message.TextContent.from(prompt),
                    image));
            var request = dev.langchain4j.model.chat.request.ChatRequest.builder()
                    .messages(userMessage)
                    .build();
            var response = model.chat(request);
            String text = response == null || response.aiMessage() == null
                    ? null : response.aiMessage().text();
            if (text == null || text.isBlank()) {
                return "loadImage: 视觉模型未返回文字描述（图片 " + path.getFileName() + "）。";
            }
            return truncate(text.strip());
        } catch (RuntimeException e) {
            log.warn("loadImage 读图失败: {} - {}", path, e.getMessage());
            return "loadImage: 读图失败 - " + shortError(e);
        }
    }

    /** 解析视觉模型档案：设置指定的档案 → 当前会话生效档案。 */
    private top.dddpeter.himate.model.ModelProfile resolveVisionProfile(Object memoryId) {
        String configured = tuningSettings.visionProfileIdOrDefault();
        if (configured != null && !configured.isBlank()) {
            var found = profileCatalog.findById(configured);
            if (found != null) {
                return found;
            }
            log.warn("loadImage 配置的视觉档案不存在，回退会话档案: id={}", configured);
        }
        var registry = registryProvider == null ? null : registryProvider.getIfAvailable();
        if (registry == null) {
            return null;
        }
        String sessionId = memoryId == null ? null : memoryId.toString();
        return sessionId == null ? null : registry.sessionProfileOf(sessionId);
    }

    /** 描述截断：超长只砍尾，并标注截断。 */
    private static String truncate(String text) {
        if (text.length() <= MAX_DESC_CHARS) {
            return text;
        }
        return text.substring(0, MAX_DESC_CHARS) + "…（描述过长，已截断）";
    }

    /** 异常转短文案：不把堆栈/长报文灌进上下文。 */
    private static String shortError(RuntimeException e) {
        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        String lower = msg.toLowerCase();
        if (lower.contains("image") || lower.contains("vision") || lower.contains("multimodal")
                || lower.contains("不支持")) {
            return "视觉模型可能不支持图片输入，请在「设置 → 模型」确认该档案的视觉能力（"
                    + msg.substring(0, Math.min(120, msg.length())) + "）";
        }
        return msg.length() > 200 ? msg.substring(0, 200) : msg;
    }

    /**
     * 路径判定：存储根内放行；根外按真实路径（符号链接落地）走允许目录白名单。
     * 白名单解析器不可用（测试桩为 null）时只认存储根——与旧行为一致。
     */
    private boolean isAllowed(Path path) {
        if (path.startsWith(storageRoot)) {
            return true;
        }
        if (shellSettings == null) {
            return false;
        }
        Path real;
        try {
            real = path.toRealPath();
        } catch (IOException e) {
            // 悬空链接等无法落地：视为不可访问（存在性交给 exists 检查前拒绝）
            return false;
        }
        return shellSettings.isAllowed(real);
    }
}
