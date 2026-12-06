package top.dddpeter.himate.media;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.Map;

/**
 * 媒体 provider 实例（PLAN-MEDIA-UI R1）：{@code media_providers} 表一行一实例。
 *
 * <p>多实例模型：{@code id} 用户可读实例 id（如 {@code sensenova-2}），{@code type} 厂商类型
 * （决定 {@link MediaProviderFactory} 实现类）。同名厂商可配多个实例（不同账号/Key）。
 *
 * @param id        实例 id（用户可读，全局唯一）
 * @param type      厂商类型（sensenova，预留 dall-e/wanx）
 * @param name      展示名
 * @param enabled   是否启用（禁用后不参与路由）
 * @param priority  优先级（数字越小越优先；default-provider 为空时生效）
 * @param endpoint  服务端点
 * @param apiKey    鉴权密钥（DB 明文，接口层脱敏）
 * @param model     默认模型名
 * @param params    厂商私有参数（size / watermark 等）
 * @param createdAt 创建时间戳（ms）
 * @param updatedAt 更新时间戳（ms）
 */
public record MediaProviderEntity(
        String id,
        String type,
        String name,
        boolean enabled,
        int priority,
        String endpoint,
        String apiKey,
        String model,
        Map<String, String> params,
        long createdAt,
        long updatedAt
) {

    private static final ObjectMapper PARAMS_MAPPER = new ObjectMapper();

    public MediaProviderEntity {
        params = params == null ? Map.of() : Map.copyOf(params);
    }

    /** 读取 params 中的值，缺失/空白返回默认值。 */
    public String param(String key, String defaultValue) {
        String v = params.get(key);
        return v == null || v.isBlank() ? defaultValue : v;
    }

    /** params → JSON 字符串（落库用）；序列化失败返回 null（降级为空参数）。 */
    public String paramsJson() {
        try {
            return PARAMS_MAPPER.writeValueAsString(params);
        } catch (Exception e) {
            return null;
        }
    }

    /** JSON 字符串 → params（读库用）；解析失败返回空 Map。 */
    public static Map<String, String> parseParams(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, String> raw = PARAMS_MAPPER.readValue(json,
                    PARAMS_MAPPER.getTypeFactory().constructMapType(HashMap.class, String.class, String.class));
            return raw == null ? Map.of() : Map.copyOf(raw);
        } catch (Exception e) {
            return Map.of();
        }
    }
}
