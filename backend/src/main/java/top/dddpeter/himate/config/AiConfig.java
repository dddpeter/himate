package top.dddpeter.himate.config;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Configuration;
import top.dddpeter.himate.model.ModelProfile;
import top.dddpeter.himate.service.ModelProfileCatalog;

import java.time.Duration;

/**
 * 模型档案 env 一次性导入与默认档案指针维护。
 *
 * <p>启动时把 .env 的模型配置（LLM_* 通用 / HQAI_* 网关）导入 SQLite（model_profiles 表 +
 * app_config 指针），此后 DB 是唯一事实源；标记位 model_env_migrated 置位后 env 变更不再生效，
 * 改模型请走设置界面（增删改即时生效）。
 *
 * <p>HQAI 双凭证（keyId+secretKey）单 apiKey 字段装不下：PLAN-MEDIA-UI R3 起凭证已随档案
 * 写入 DB（key_id/secret_key 列），删除 env 凭证不影响已导入的 hqai 档案（DB 是唯一事实源）。
 */
@Slf4j
@Configuration
public class AiConfig {

    /** 默认档案 KV 指针 key。 */
    public static final String DEFAULT_PROFILE_KEY = "default_profile_id";
    /** 默认档案 id。 */
    public static final String DEFAULT_PROFILE_ID = "default";

    private static final Duration DEMO_TIMEOUT = Duration.ofSeconds(120);

    /** 环境变量迁移标记（一次性导入用；置 true 后不再自动迁移）。 */
    public static final String MIGRATED_FLAG_KEY = "model_env_migrated";

    private final ModelProfileCatalog catalog;
    /** Agent 参数（PLAN-MEDIA-UI R3）：温度分档界面化后每请求读当前值。 */
    private final AgentTuningSettings tuningSettings;

    public AiConfig(ModelProfileCatalog catalog, AgentTuningSettings tuningSettings) {
        this.catalog = catalog;
        this.tuningSettings = tuningSettings;
        ensureDefaultProfile();
    }

    /**
     * 启动期一次性导入 .env（幂等）：
     * <ol>
     *   <li>标记位已置（model_env_migrated=true）→ 完全跳过，DB 是唯一事实源；</li>
     *   <li>DB 已有 default 指针且档案存在 → 只补导入缺失的 env 档案，不动默认指针；</li>
     *   <li>否则把 env 三路凭证全部建档（LLM_*、HQAI_*），默认指针指向优先级最高者。</li>
     * </ol>
     */
    private void ensureDefaultProfile() {
        repairMissingFields();
        if ("true".equals(catalog.metaStore().getConfig(MIGRATED_FLAG_KEY))) {
            log.info("模型 env 迁移标记已置，跳过导入（DB 为唯一事实源）");
            return;
        }
        ModelProfile llmProfile = buildLlmProfile();
        ModelProfile hqaiProfile = buildHqaiProfile();
        boolean freshInstall = catalog.metaStore().getConfig(DEFAULT_PROFILE_KEY) == null;

        if (llmProfile != null) {
            llmProfile.setId("default");
            catalog.upsert(llmProfile);
            catalog.metaStore().putConfig(DEFAULT_PROFILE_KEY, "default");
            log.info("已导入 env 通用模型档案为默认: protocol={} model={}",
                    llmProfile.getProtocol(), llmProfile.getModel());
        }
        if (hqaiProfile != null) {
            hqaiProfile.setId("env-hqai");
            hqaiProfile.setName("HQAI 网关（env 迁移）");
            catalog.upsert(hqaiProfile);
            log.info("已导入 env HQAI 档案: model={}", hqaiProfile.getModel());
            if (freshInstall && llmProfile == null) {
                catalog.metaStore().putConfig(DEFAULT_PROFILE_KEY, "env-hqai");
            }
        }
        if (llmProfile == null && hqaiProfile == null && freshInstall) {
            ModelProfile demo = new ModelProfile();
            demo.setId("default");
            demo.setName("演示端点");
            demo.setProtocol(ModelProfile.PROTOCOL_DEMO);
            demo.setModel("gpt-4o-mini");
            catalog.upsert(demo);
            catalog.metaStore().putConfig(DEFAULT_PROFILE_KEY, "default");
            log.info("env 无任何模型凭证，默认档案为 demo 端点");
        }
        catalog.metaStore().putConfig(MIGRATED_FLAG_KEY, "true");
    }

    /**
     * 自检修复：默认档案的 baseUrl/apiKey/model 为空且 env 有对应值时补写。
     * 防 env 导入早期版本在环境变量未就绪时落 NULL（如构造期先于 shell env 生效）。
     */
    private void repairMissingFields() {
        ModelProfile def = defaultProfile();
        if (def == null || !hasText(def.getId())) {
            return;
        }
        boolean dirty = false;
        if (def.getBaseUrl() == null || def.getBaseUrl().isBlank()) {
            String envBaseUrl = System.getenv("LLM_BASE_URL");
            if (hasText(envBaseUrl)) {
                def.setBaseUrl(envBaseUrl);
                dirty = true;
            }
        }
        if (def.getApiKey() == null || def.getApiKey().isBlank()) {
            String envKey = System.getenv("LLM_API_KEY");
            if (hasText(envKey) && ModelProfile.PROTOCOL_OPENAI.equalsIgnoreCase(def.getProtocol())) {
                def.setApiKey(envKey);
                dirty = true;
            }
        }
        if (dirty) {
            catalog.upsert(def);
            log.info("默认档案缺失字段已从 env 补写: baseUrl={}", def.getBaseUrl() != null);
        }
    }

    /** env 的 LLM_* 通用模型（openai/anthropic 协议）；未配置返回 null。 */
    private ModelProfile buildLlmProfile() {
        String apiKey = System.getenv("LLM_API_KEY");
        String model = System.getenv("LLM_MODEL");
        String provider = System.getenv("LLM_PROVIDER");
        if (!hasText(apiKey) || !hasText(model)) {
            return null;
        }
        ModelProfile p = new ModelProfile();
        p.setName("默认（env 迁移）");
        p.setProtocol(hasText(provider) && "anthropic".equalsIgnoreCase(provider)
                ? ModelProfile.PROTOCOL_ANTHROPIC : ModelProfile.PROTOCOL_OPENAI);
        p.setBaseUrl(System.getenv("LLM_BASE_URL"));
        p.setApiKey(apiKey);
        p.setModel(model);
        return p;
    }

    /** env 的 HQAI_* 模型；未配置返回 null。凭证写入档案（PLAN-MEDIA-UI R3：DB 事实源，删 env 后档案仍可用）。 */
    private ModelProfile buildHqaiProfile() {
        String keyId = System.getenv("HQAI_KEY_ID");
        String secret = System.getenv("HQAI_SECRET_KEY");
        if (!hasText(keyId) || !hasText(secret)) {
            return null;
        }
        ModelProfile p = new ModelProfile();
        p.setProtocol(ModelProfile.PROTOCOL_HQAI);
        p.setKeyId(keyId);
        p.setSecretKey(secret);
        p.setModel(hasText(System.getenv("HQAI_MODEL_NAME"))
                ? System.getenv("HQAI_MODEL_NAME") : "kimi-k2.6");
        return p;
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    // ==================== 温度分档与 demo 模型构建（供 ModelFactory） ====================

    /**
     * 按链路读温度（chat/research/docqa/classify）：db（界面设置）优先，yml/env 只作首次默认值。
     * 每次构建模型请求时调用，改完下一轮对话即生效。
     */
    public double temperatureOf(String profile) {
        return tuningSettings.temperatureOf(profile);
    }

    /** frequency penalty（null = 未设置不透传）：OpenAI 兼容协议构建模型时读取。 */
    public Double frequencyPenaltyOrNull() {
        return tuningSettings.frequencyPenaltyOrNull();
    }

    /** presence penalty（null = 未设置不透传）：OpenAI 兼容协议构建模型时读取。 */
    public Double presencePenaltyOrNull() {
        return tuningSettings.presencePenaltyOrNull();
    }

    /** 默认通道是否支持真流式：仅 demo 档案不支持（流式返回 '?'，降级为同步分句推送）。 */
    public boolean realStreamingAvailable() {
        ModelProfile p = defaultProfile();
        return p == null || !ModelProfile.PROTOCOL_DEMO.equals(p.getProtocol());
    }

    /**
     * 当前默认档案；DB 损坏时返回 null（调用方回退 demo 行为）。
     *
     * <p>指针可能指向已被关闭的档案（用户先设为默认、后关闭），此时按列表顺序
     * 回退到第一个仍启用的档案；一个都没有则返回 null（demo 兜底）。
     */
    public ModelProfile defaultProfile() {
        String id = catalog.metaStore().getConfig(DEFAULT_PROFILE_KEY);
        if (id != null) {
            ModelProfile p = catalog.findById(id);
            if (p != null && p.enabledOrDefault()) {
                return p;
            }
        }
        return catalog.list().stream().filter(ModelProfile::enabledOrDefault).findFirst().orElse(null);
    }

    /** demo 档案的同步模型（langchain4j 公共演示端点）。 */
    public ChatModel demoChatModel() {
        return dev.langchain4j.model.openai.OpenAiChatModel.builder()
                .baseUrl("http://langchain4j.dev/demo/openai/v1")
                .apiKey("demo")
                .modelName("gpt-4o-mini")
                .temperature(temperatureOf("chat"))
                .timeout(DEMO_TIMEOUT)
                .build();
    }

    /** demo 档案的流式模型。 */
    public StreamingChatModel demoStreamingChatModel() {
        return dev.langchain4j.model.openai.OpenAiStreamingChatModel.builder()
                .baseUrl("http://langchain4j.dev/demo/openai/v1")
                .apiKey("demo")
                .modelName("gpt-4o-mini")
                .timeout(DEMO_TIMEOUT)
                .build();
    }
}
