package top.dddpeter.himate.config;

import org.junit.jupiter.api.Test;
import top.dddpeter.himate.model.ModelProfile;
import top.dddpeter.himate.service.ModelProfileCatalog;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ModelFactory 校验、流式能力判定与输出上限单测（模型实例构建不联网，可直构断言）。
 *
 * <p>输出上限（maxTokens）是结构保护：openai/hqai 分支历史漏传导致弱模型复读烧 5.7 万字符
 * 才被强停（2026-12-12），修复后缺省 32768、档案显式配置优先——复读烧满即停，损失有界。
 */
class ModelFactoryTest {

    private AiConfig newAiConfig() {
        ModelProfileCatalog catalog = mock(ModelProfileCatalog.class);
        when(catalog.metaStore()).thenReturn(mock(top.dddpeter.himate.db.SessionMetaStore.class));
        when(catalog.findById("default")).thenReturn(null);
        return new AiConfig(catalog, new AgentTuningSettings(
                mock(top.dddpeter.himate.db.SessionMetaStore.class), 0.5, 0.2, 0.2, 0.0, 8, 15, 25, false));
    }

    private ModelFactory newFactory() {
        return new ModelFactory(new top.dddpeter.himate.llm.LlmStreamCancellation(),
                newAiConfig(), null, null, "http://hqai.example/passthrough", "", "", true);
    }

    private ModelProfile profile(String protocol, String apiKey, String model) {
        ModelProfile p = new ModelProfile();
        p.setId("p1");
        p.setName("测试档案");
        p.setProtocol(protocol);
        p.setApiKey(apiKey);
        p.setModel(model);
        return p;
    }

    @Test
    void openaiProfileRequiresApiKeyAndModel() {
        ModelFactory factory = newFactory();
        assertThrows(IllegalArgumentException.class,
                () -> factory.validate(profile("openai", "", "deepseek-chat")));
        assertThrows(IllegalArgumentException.class,
                () -> factory.validate(profile("openai", "sk-x", "")));
    }

    @Test
    void anthropicProfileRequiresApiKeyAndModel() {
        ModelFactory factory = newFactory();
        assertThrows(IllegalArgumentException.class,
                () -> factory.validate(profile("anthropic", null, "claude-sonnet-4-5")));
        assertThrows(IllegalArgumentException.class,
                () -> factory.validate(profile("anthropic", "ak-x", null)));
    }

    @Test
    void hqaiProfileNeedsNoCredentials() {
        ModelFactory factory = newFactory();
        factory.validate(profile("hqai", null, null));
    }

    @Test
    void unknownProtocolRejected() {
        ModelFactory factory = newFactory();
        assertThrows(IllegalArgumentException.class,
                () -> factory.validate(profile("gemini", "k", "m")));
    }

    @Test
    void blankNameRejected() {
        ModelFactory factory = newFactory();
        ModelProfile p = profile("openai", "sk", "m");
        p.setName(" ");
        assertThrows(IllegalArgumentException.class, () -> factory.validate(p));
    }

    @Test
    void defaultProfileStreamingDependsOnServerConfig() {
        ModelFactory factory = newFactory();
        // 测试环境 DB 无默认档案 → 默认档案按 demo 兜底不可真流式；自定义档案中 demo 协议也不可流式
        assertFalse(factory.streamingCapable(null));
        assertTrue(factory.streamingCapable(profile("openai", "sk", "m")));
        assertTrue(factory.streamingCapable(profile("hqai", null, null)));
        assertFalse(factory.streamingCapable(profile("demo", null, "gpt-4o-mini")));
    }

    // ==================== 输出上限（maxTokens）结构保护 ====================

    /** 解包 SelfHealing 装饰器后反射读 OpenAi*Model.defaultRequestParameters.maxOutputTokens（参数类私有，无公开访问器）。 */
    private static int maxTokensOf(Object model) throws Exception {
        Object target = model;
        while (!target.getClass().getName().startsWith("dev.langchain4j.model.openai.OpenAi")) {
            Field delegate = target.getClass().getDeclaredField("delegate");
            delegate.setAccessible(true);
            target = delegate.get(target);
        }
        Field paramsField = target.getClass().getDeclaredField("defaultRequestParameters");
        paramsField.setAccessible(true);
        Object params = paramsField.get(target);
        Field field = params.getClass().getSuperclass().getDeclaredField("maxOutputTokens");
        field.setAccessible(true);
        Integer value = (Integer) field.get(params);
        assertNotNull(value, "OpenAI 请求必须携带 maxOutputTokens（输出上限缺省有界）");
        return value;
    }

    @Test
    void openaiChatModelCarriesDefaultMaxTokens() throws Exception {
        ModelFactory factory = newFactory();
        assertEquals(32768, maxTokensOf(factory.chatModelOf(profile("openai", "sk", "m"))),
                "档案未配置时缺省 32768，复读烧满即停");
    }

    @Test
    void openaiChatModelHonorsProfileMaxTokens() throws Exception {
        ModelFactory factory = newFactory();
        ModelProfile p = profile("openai", "sk", "m");
        p.setMaxTokens(32768);
        assertEquals(32768, maxTokensOf(factory.chatModelOf(p)), "档案显式配置优先");
    }

    @Test
    void openaiStreamingModelCarriesDefaultMaxTokens() throws Exception {
        ModelFactory factory = newFactory();
        assertEquals(32768, maxTokensOf(factory.streamingChatModelOf(profile("openai", "sk", "m"))),
                "流式分支同样必须携带输出上限");
    }

    @Test
    void hqaiModelsCarryDefaultMaxTokens() throws Exception {
        ModelFactory factory = newFactory();
        assertEquals(32768, maxTokensOf(factory.chatModelOf(profile("hqai", null, null))),
                "HQAI 同步分支同口径");
        assertEquals(32768, maxTokensOf(factory.streamingChatModelOf(profile("hqai", null, null))),
                "HQAI 流式分支同口径");
    }

    @Test
    void openaiTestModelIsCappedAt64() throws Exception {
        ModelFactory factory = newFactory();
        assertEquals(64, maxTokensOf(factory.testChatModel(profile("openai", "sk", "m"))),
                "连通性测试短调用与 anthropic 分支对齐，不烧大输出");
    }

    // ==================== 采样惩罚透传（frequency/presence penalty） ====================

    /** 反射读 OpenAi*Model.defaultRequestParameters 上的 Double 参数（frequencyPenalty/presencePenalty）。 */
    private static Double samplingOf(Object model, String field) throws Exception {
        Object target = model;
        while (!target.getClass().getName().startsWith("dev.langchain4j.model.openai.OpenAi")) {
            Field delegate = target.getClass().getDeclaredField("delegate");
            delegate.setAccessible(true);
            target = delegate.get(target);
        }
        Field paramsField = target.getClass().getDeclaredField("defaultRequestParameters");
        paramsField.setAccessible(true);
        Object params = paramsField.get(target);
        Field f = params.getClass().getSuperclass().getDeclaredField(field);
        f.setAccessible(true);
        return (Double) f.get(params);
    }

    /** 构造带采样惩罚 db 配置的工厂（null = 不配置，走未透传分支）。 */
    private ModelFactory newFactoryWithSampling(Double freq, Double pres) {
        top.dddpeter.himate.db.SessionMetaStore store = mock(top.dddpeter.himate.db.SessionMetaStore.class);
        if (freq != null) {
            when(store.getConfig(AgentTuningSettings.KEY_SAMPLING_FREQUENCY)).thenReturn(String.valueOf(freq));
        }
        if (pres != null) {
            when(store.getConfig(AgentTuningSettings.KEY_SAMPLING_PRESENCE)).thenReturn(String.valueOf(pres));
        }
        ModelProfileCatalog catalog = mock(ModelProfileCatalog.class);
        when(catalog.metaStore()).thenReturn(store);
        when(catalog.findById("default")).thenReturn(null);
        var tuning = new AgentTuningSettings(store, 0.5, 0.2, 0.2, 0.0, 8, 15, 25, false);
        return new ModelFactory(new top.dddpeter.himate.llm.LlmStreamCancellation(),
                new AiConfig(catalog, tuning), null, null, "http://hqai.example/passthrough", "", "", true);
    }

    @Test
    void openaiModelSamplingPenaltiesNotCarriedByDefault() throws Exception {
        ModelFactory factory = newFactory();
        assertNull(samplingOf(factory.chatModelOf(profile("openai", "sk", "m")), "frequencyPenalty"),
                "未配置时不透传，走上游默认");
        assertNull(samplingOf(factory.chatModelOf(profile("openai", "sk", "m")), "presencePenalty"));
    }

    @Test
    void openaiModelsCarryConfiguredSamplingPenalties() throws Exception {
        ModelFactory factory = newFactoryWithSampling(0.5, -0.2);
        var sync = factory.chatModelOf(profile("openai", "sk", "m"));
        assertEquals(0.5, samplingOf(sync, "frequencyPenalty"), "db 配置的 frequency 透传");
        assertEquals(-0.2, samplingOf(sync, "presencePenalty"), "db 配置的 presence 透传");
        assertEquals(0.5, samplingOf(factory.streamingChatModelOf(profile("openai", "sk", "m")), "frequencyPenalty"),
                "流式分支同口径透传");
    }
}
