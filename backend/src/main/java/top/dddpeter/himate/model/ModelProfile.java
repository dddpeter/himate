package top.dddpeter.himate.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

/**
 * 用户自定义模型档案（存 model_providers 表）。
 *
 * <p>protocol=hqai 时优先使用档案自带的 keyId/secretKey 双凭证（PLAN-MEDIA-UI R3 起
 * 可在模型 Tab 界面配置，DB 是事实源）；档案未配凭证时回退服务端 env 的 HQAI_*——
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

    /**
     * 是否支持图片输入（视觉）。
     *
     * <p>三态：null=未标注，按「支持」处理（当前绝大多数模型都支持读图，默认关闭会误伤）；
     * true=支持；false=明确不支持（用户手动关闭）。
     */
    private Boolean vision;

    /**
     * 图片直注开关（visionPassthrough）：开启时图片以 {@code ImageContent} 直注 UserMessage，
     * 关闭（默认）时走 {@code [image:/abs/path]} 路径标签（loadImage 用视觉模型读图，只回文字描述）。
     *
     * <p>2026-12-12 双网关对照探针实证：同一张 601KB / 1024×1024 照片，书生网关 vision
     * 计价 1024 token（模型真看图）；agnes 网关按文本计 base64 计 62.7 万 token 超窗拒绝。
     * 直注只允许在 vision 计价正常的网关开启——按文本计价的网关开启即砖死会话
     * （UserMessage 处于压缩保留区不可折叠，一张图永久超窗）。
     */
    private Boolean visionPassthrough;

    /**
     * 是否启用该档案。关闭后不出现在聊天页模型选择器，也不参与默认模型回退；
     * null 视为启用（存量档案默认可用）。
     */
    private Boolean enabled;
    /** 上下文窗口（token 数，仅展示用；来自 models.dev limit.context）。 */
    private Long contextWindow;

    /** HQAI 凭证 keyId（protocol=hqai 时使用；空时回退服务端 env，PLAN-MEDIA-UI R3 起可入 DB）。 */
    private String keyId;
    /** HQAI 凭证 secretKey（protocol=hqai 时使用；空时回退服务端 env，PLAN-MEDIA-UI R3 起可入 DB）。 */
    private String secretKey;

    /** 保存后把该档案设为默认（前端"设为默认"按钮）。 */
    private Boolean setDefault;

    /** 挂靠的提供商 id（llm_providers 表）；运行时保存链路为空时按凭证指纹 find-or-create。 */
    private String providerId;

    /** 提供商显示名（读时由 Catalog JOIN 回填；usage 事件徽章用）。 */
    private String providerName;

    /** 提供商品牌色（读时由 Catalog JOIN 回填；usage 事件徽章用）。 */
    private String providerColor;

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

    /** 是否支持图片输入（视觉）；未标注按支持处理。 */
    public boolean visionEnabled() {
        return vision == null || vision;
    }

    /** 图片直注是否开启；默认关闭（走 [image:/path] 路径标签 + loadImage 工具）。 */
    public boolean visionPassthroughEnabled() {
        return visionPassthrough != null && visionPassthrough;
    }

    /** 是否启用；未标注按启用处理。 */
    public boolean enabledOrDefault() {
        return enabled == null || enabled;
    }
}
