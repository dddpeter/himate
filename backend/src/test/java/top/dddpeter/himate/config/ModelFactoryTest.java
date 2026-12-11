package top.dddpeter.himate.config;

import org.junit.jupiter.api.Test;
import top.dddpeter.himate.model.ModelProfile;
import top.dddpeter.himate.service.ModelProfileCatalog;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ModelFactory 校验与流式能力判定单测（模型实例构建依赖网络客户端，属集成范围）。
 */
class ModelFactoryTest {

    private AiConfig newAiConfig() {
        ModelProfileCatalog catalog = mock(ModelProfileCatalog.class);
        when(catalog.metaStore()).thenReturn(mock(top.dddpeter.himate.db.SessionMetaStore.class));
        when(catalog.findById("default")).thenReturn(null);
        return new AiConfig(catalog, new AgentTuningSettings(
                mock(top.dddpeter.himate.db.SessionMetaStore.class), 0.5, 0.2, 0.2, 0.0, 8, 15, 25, false, true));
    }

    private ModelFactory newFactory() {
        return new ModelFactory(new top.dddpeter.himate.llm.LlmStreamCancellation(),
                newAiConfig(), null, "http://hqai.example/passthrough", "", "", true);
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
}
