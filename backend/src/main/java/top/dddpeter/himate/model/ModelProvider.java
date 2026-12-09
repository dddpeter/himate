package top.dddpeter.himate.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

/**
 * 模型提供商实体（存 llm_providers 表）：凭证（protocol/baseUrl/apiKey，hqai 另有双凭证）
 * 收归提供商，模型档案（model_providers 表）通过 provider_id 挂靠。
 *
 * <p>color 为品牌色（前端徽章圆点展示用，如 #4D6BFE）；name/color 为空时由
 * {@link ProviderPresets} 按 protocol+baseUrl 推导。
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class ModelProvider {

    private String id;
    private String name;
    private String protocol;
    private String baseUrl;
    private String apiKey;
    /** HQAI 凭证 keyId（protocol=hqai 时使用；空时回退服务端 env）。 */
    private String keyId;
    /** HQAI 凭证 secretKey（protocol=hqai 时使用；空时回退服务端 env）。 */
    private String secretKey;
    /** 品牌色（徽章圆点）；空时按注册表推导。 */
    private String color;

    public boolean isHqai() {
        return ModelProfile.PROTOCOL_HQAI.equalsIgnoreCase(protocol);
    }
}
