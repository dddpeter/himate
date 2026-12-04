package top.dddpeter.himate.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

/**
 * 用户自定义模型档案（存 app_config KV，key=model_profiles）。
 *
 * <p>protocol=hqai 时忽略 baseUrl/apiKey/maxTokens，复用服务端 .env 的 HQAI 凭证——
 * HQAI 需要 keyId+secretKey 双凭证，单 apiKey 字段承载不了。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class ModelProfile {

    public static final String PROTOCOL_OPENAI = "openai";
    public static final String PROTOCOL_ANTHROPIC = "anthropic";
    public static final String PROTOCOL_HQAI = "hqai";
    /** langchain4j 公共演示端点（无凭证兜底，流式不支持中文）。 */
    public static final String PROTOCOL_DEMO = "demo";

    private String id;
    private String name;
    private String protocol;
    private String baseUrl;
    private String apiKey;
    private String model;
    private Integer maxTokens;
    /** 是否启用流式输出（默认 true；个别兼容网关不支持时关掉）。 */
    private Boolean streaming;
    /** 是否为推理模型（输出 think/reasoning 内容；来自 models.dev 能力标注）。 */
    private Boolean reasoning;

    /** 是否支持图片输入（视觉）；未标记时上传图片仍会尝试，但界面会提示先确认模型能力。 */
    private Boolean vision;
    /** 上下文窗口（token 数，仅展示用；来自 models.dev limit.context）。 */
    private Long contextWindow;
    /** 保存后把该档案设为默认（前端"设为默认"按钮）。 */
    private Boolean setDefault;

    public boolean isHqai() {
        return PROTOCOL_HQAI.equalsIgnoreCase(protocol);
    }

    /** streaming 未设置时默认 true。 */
    public boolean streamingEnabled() {
        return streaming == null || streaming;
    }

    public boolean reasoningEnabled() {
        return reasoning != null && reasoning;
    }

    /** 是否支持图片输入（视觉）。 */
    public boolean visionEnabled() {
        return vision != null && vision;
    }
}
