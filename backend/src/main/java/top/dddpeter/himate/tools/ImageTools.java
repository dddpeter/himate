package top.dddpeter.himate.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 图片查看工具：诚实拒绝路线。
 *
 * <p>为什么不再返回图片数据：工具结果只能以纯文本回传，图片 base64 作为文本会被任何
 * 网关按文本 token 计价——2026-12-12 双网关对照探针实证，同一张 601KB / 1024×1024
 * 照片，其 base64（82 万字符）在 agnes 被计 62.7 万 token 直接超窗拒绝；书生网关对文本
 * 同样按 token 收费，文本路线在任何网关都是死路。而 OpenAI 兼容协议的 tool 消息不支持
 * image part（LangChain4j AiServices 的 tool result 仅文本），无法复刻 picoclaw 的
 * image_url 注入。结论：图片字节永远不走文本通道。
 *
 * <p>看图的唯一通道：visionPassthrough=1 档案的 UserMessage ImageContent 直注
 * （书生实测 vision 计价 1024 token/百万像素，模型真看图）。本工具因此只做
 * 存在性校验 + 诚实告知模型「该图片无法在当前链路查看」，引导用户切换档案。
 * 文本短、零计价风险。
 *
 * <p>路径安全：存储根内放行（上传产物）；根外绝对路径按 {@link ShellSettings}
 * 允许目录白名单校验（与 readFile/parseDocument 同一套口径），白名单外拒绝。
 */
@Component
public class ImageTools {

    private static final Logger log = LoggerFactory.getLogger(ImageTools.class);

    /** 路径安全校验用的存储根目录（注入时用 FileStorageService.getRootPath）。 */
    private final Path storageRoot;

    /** 允许目录白名单（与 readFile/parseDocument 同口径的根外路径判定）。 */
    private final ShellSettings shellSettings;

    @Autowired
    public ImageTools(FileStorageService storageService, ShellSettings shellSettings) {
        this(Path.of(storageService.getRootPath()).toAbsolutePath().normalize(), shellSettings);
    }

    /** 测试用：直接指定存储根（白名单外路径一律拒绝）。 */
    ImageTools(Path storageRoot) {
        this(storageRoot, null);
    }

    ImageTools(Path storageRoot, ShellSettings shellSettings) {
        this.storageRoot = storageRoot;
        this.shellSettings = shellSettings;
    }

    @Tool("查询本地图片是否存在。注意：本工具无法返回图片内容——工具结果仅支持纯文本，"
            + "图片字节按文本 token 计价会撑爆上下文窗口。若用户需要分析图片内容，"
            + "请告知其切换到开启视觉直注的模型档案，图片会随消息自动注入。")
    public String loadImage(
            @P("图片绝对路径，通常来自消息里的 [image:/path] 标签") String imagePath) {
        if (imagePath == null || imagePath.isBlank()) {
            return "loadImage: 路径不能为空";
        }
        try {
            Path path = Path.of(imagePath).toAbsolutePath().normalize();
            if (!isAllowed(path)) {
                log.warn("loadImage 路径越界: {} 不在存储根 {} 内，也不在允许目录白名单内", path, storageRoot);
                return "loadImage: 路径非法（不在存储根或允许目录内）";
            }
            if (!Files.exists(path)) {
                return "loadImage: 文件不存在：" + path;
            }
            long size = Files.size(path);
            return "loadImage: 图片 " + path.getFileName() + "（" + (size / 1024) + "KB）存在，"
                    + "但当前链路无法查看：工具结果仅支持纯文本，返回图片数据会按文本 token 计价"
                    + "直接撑爆上下文窗口。如需分析图片内容，请告知用户切换到开启视觉直注"
                    + "（visionPassthrough）的模型档案，图片会随消息自动注入。";
        } catch (IOException e) {
            log.warn("loadImage 探测失败: {} - {}", imagePath, e.getMessage());
            return "loadImage: 文件状态探测失败 - " + e.getMessage();
        }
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
