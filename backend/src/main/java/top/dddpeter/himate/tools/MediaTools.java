package top.dddpeter.himate.tools;

import top.dddpeter.himate.media.MediaCapability;
import top.dddpeter.himate.media.MediaProviderRegistry;
import top.dddpeter.himate.media.MediaRequest;
import top.dddpeter.himate.media.MediaResult;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 媒体生成工具集（LangChain4j {@code @Tool} 门面）。
 *
 * <p>本类是 <b>薄壳</b>：保持稳定的 {@code @Tool} 方法签名供编排层调用，
 * 实际生成委托给 {@link MediaProviderRegistry}，由它按能力路由到具体 provider
 * （SenseNova / DALL-E / 通义万相…）。新增厂商只需新增 {@code MediaProvider} 实现，
 * 本类与编排层无需改动。
 *
 * <p>{@code @Tool} 方法返回的资源 URL：
 * <ul>
 *   <li>已本地化 → 返回 {@code /files/<filename>}（由静态资源映射对外暴露）</li>
 *   <li>未本地化 → 返回 provider 原始远端 URL</li>
 * </ul>
 */
@Component
public class MediaTools {

    private static final Logger log = LoggerFactory.getLogger(MediaTools.class);

    /** 本地文件对外暴露的 URL 前缀，需与 {@code WebMvcConfig} 静态资源映射对齐。 */
    private static final String LOCAL_URL_PREFIX = "/files/";

    private final MediaProviderRegistry registry;

    public MediaTools(MediaProviderRegistry registry) {
        this.registry = registry;
    }

    @Tool("根据描述生成图片，返回图片 URL。style 可为 realistic/anime/sketch；size 可为 1:1/16:9/9:16/2:3/3:2/4k，留空则用默认 16:9。")
    public String generateImage(
            @P("图片描述") String description,
            @P("风格：realistic/anime/sketch") String style,
            @P("尺寸比例：1:1/16:9/9:16/2:3/3:2/4k，可留空") String size) {
        log.debug("画图请求: {} [{}] size={}", description, style, size);
        return resolve(generateImageFile(description, style, resolveSize(size)), "图片生成失败");
    }

    /** 编排层入口：生成图片（尺寸用配置默认）。 */
    public MediaResult generateImageFile(String description, String style) {
        return generateImageFile(description, style, null);
    }

    /** 编排层入口：生成图片，size 可为 null（用配置默认）或 WxH。 */
    public MediaResult generateImageFile(String description, String style, String size) {
        var options = new java.util.HashMap<String, String>();
        options.put("style", style == null ? "" : style);
        if (size != null && !size.isBlank()) {
            options.put("size", size);
        }
        MediaRequest req = new MediaRequest(description, MediaCapability.IMAGE, options);
        return registry.generate(req);
    }

    /**
     * 从自然语言解析出 SenseNova 建议分辨率（官方 2K/4K 常量，均为 32 倍数）。
     * 不匹配返回 null，由 provider 用配置默认值。
     */
    public static String resolveSize(String message) {
        if (message == null || message.isBlank()) {
            return null;
        }
        String m = message.toLowerCase();
        if (m.contains("4k")) {
            return "4096x4096";
        }
        if (m.contains("1:1") || m.contains("方形") || m.contains("正方")) {
            return "2048x2048";
        }
        if (m.contains("16:9") || m.contains("横屏") || m.contains("横版") || m.contains("宽屏")) {
            return "2720x1536";
        }
        if (m.contains("9:16") || m.contains("竖屏") || m.contains("竖版")) {
            return "1536x2720";
        }
        if (m.contains("2:3") || m.contains("竖幅")) {
            return "1664x2496";
        }
        if (m.contains("3:2") || m.contains("横幅")) {
            return "2496x1664";
        }
        return null;
    }

    @Tool("文本转语音，返回音频 URL。voiceType 可为 male/female。")
    public String textToSpeech(
            @P("要朗读的文本") String text,
            @P("音色：male/female") String voiceType) {
        log.debug("TTS 请求: {} [{}]", text, voiceType);
        return resolve(generateSpeechFile(text, voiceType), "语音生成失败");
    }

    /** 编排层入口：文本转语音，返回原始结果。 */
    public MediaResult generateSpeechFile(String text, String voiceType) {
        MediaRequest req = new MediaRequest(text, MediaCapability.TTS,
                Map.of("voiceType", voiceType == null ? "" : voiceType));
        return registry.generate(req);
    }

    @Tool("根据主题生成 PPT 文件，返回可下载的 .pptx 链接。")
    public String generatePpt(
            @P("PPT 主题") String topic,
            @P("大纲 JSON，可为空") String outlineJson) {
        log.debug("PPT 请求: {} outline={}", topic, outlineJson);
        return resolve(generatePptFile(topic), "PPT 生成失败");
    }

    /** 编排层入口：生成 PPT 文件，返回原始结果。 */
    public MediaResult generatePptFile(String topic) {
        MediaRequest req = new MediaRequest(topic, MediaCapability.PPT, Map.of());
        return registry.generate(req);
    }

    /** 将生成结果转为对外可访问的 URL；失败/无产物路径时返回明确的文字提示（不依赖外部占位图服务）。 */
    private String resolve(MediaResult result, String failHint) {
        if (!result.success()) {
            String msg = result.errorMessage() == null ? failHint : (failHint + ": " + result.errorMessage());
            log.warn("{}: {}", failHint, result.errorMessage());
            return "【" + failHint + "】" + msg;
        }
        if (result.location() == null || result.location().isBlank()) {
            // 生成成功但产物路径缺失：@Tool 返回 null 会变成空工具结果，严格网关会拒绝该序列
            log.warn("{}: 生成成功但未返回文件位置", failHint);
            return "（生成完成，但未返回文件位置，请稍后重试）";
        }
        return result.location();
    }

}
