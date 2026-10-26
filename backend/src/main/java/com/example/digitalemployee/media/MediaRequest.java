package com.example.digitalemployee.media;

import java.util.Map;

/**
 * 媒体生成请求（值对象）。
 *
 * @param prompt      用户描述（画图提示词 / 要朗读的文本 / PPT 主题）
 * @param capability  请求的能力类型，决定路由到哪类 provider
 * @param options     可选参数（可为空 Map）：style / size / voiceType / model 等，
 *                    由调用方按需传入，provider 自行解释，约定优于配置。
 */
public record MediaRequest(
        String prompt,
        MediaCapability capability,
        Map<String, String> options
) {
    public MediaRequest {
        options = options == null ? Map.of() : Map.copyOf(options);
    }

    /** 便捷构造：仅 prompt + capability，无附加参数。 */
    public static MediaRequest of(String prompt, MediaCapability capability) {
        return new MediaRequest(prompt, capability, Map.of());
    }

    /** 读取可选参数，缺失时返回默认值。 */
    public String option(String key, String defaultValue) {
        String v = options.get(key);
        return v == null || v.isBlank() ? defaultValue : v;
    }
}
