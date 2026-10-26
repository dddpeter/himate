package com.example.digitalemployee.tools;

import com.example.digitalemployee.media.MediaCapability;
import com.example.digitalemployee.media.MediaProviderRegistry;
import com.example.digitalemployee.media.MediaRequest;
import com.example.digitalemployee.media.MediaResult;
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

    @Tool("根据描述生成图片，返回图片 URL。style 可为 realistic/anime/sketch。")
    public String generateImage(
            @P("图片描述") String description,
            @P("风格：realistic/anime/sketch") String style) {
        log.info("画图请求: {} [{}]", description, style);
        return resolve(generateImageFile(description, style), "图片生成失败");
    }

    /** 编排层入口：生成图片，返回原始结果（含 URL/错误信息）。 */
    public MediaResult generateImageFile(String description, String style) {
        MediaRequest req = new MediaRequest(description, MediaCapability.IMAGE,
                Map.of("style", style == null ? "" : style));
        return registry.generate(req);
    }

    @Tool("文本转语音，返回音频 URL。voiceType 可为 male/female。")
    public String textToSpeech(
            @P("要朗读的文本") String text,
            @P("音色：male/female") String voiceType) {
        log.info("TTS 请求: {} [{}]", text, voiceType);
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
        log.info("PPT 请求: {} outline={}", topic, outlineJson);
        return resolve(generatePptFile(topic), "PPT 生成失败");
    }

    /** 编排层入口：生成 PPT 文件，返回原始结果。 */
    public MediaResult generatePptFile(String topic) {
        MediaRequest req = new MediaRequest(topic, MediaCapability.PPT, Map.of());
        return registry.generate(req);
    }

    /** 将生成结果转为对外可访问的 URL；失败时返回明确的文字提示（不依赖外部占位图服务）。 */
    private String resolve(MediaResult result, String failHint) {
        if (!result.success()) {
            String msg = result.errorMessage() == null ? failHint : (failHint + ": " + result.errorMessage());
            log.warn("{}: {}", failHint, result.errorMessage());
            return "【" + failHint + "】" + msg;
        }
        return result.location();
    }

}
