package top.dddpeter.himate.service;

import dev.langchain4j.mcp.McpToolProvider;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;
import top.dddpeter.himate.config.AiConfig;
import top.dddpeter.himate.config.ModelFactory;
import top.dddpeter.himate.memory.FileChatMemoryStore;
import top.dddpeter.himate.skills.SkillRegistry;
import top.dddpeter.himate.skills.SkillTools;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * AssistantRegistry 单测：默认档案复用注入 Bean 且缓存命中、档案失效后重建。
 */
class AssistantRegistryTest {

    @SuppressWarnings("unchecked")
    private AssistantRegistry newRegistry() {
        AiConfig aiConfig = mock(AiConfig.class);
        when(aiConfig.defaultProfile()).thenReturn(null);
        when(aiConfig.demoChatModel()).thenReturn(mock(dev.langchain4j.model.chat.ChatModel.class));
        when(aiConfig.demoStreamingChatModel()).thenReturn(mock(dev.langchain4j.model.chat.StreamingChatModel.class));
        ModelFactory modelFactory = new ModelFactory(aiConfig, "http://hqai.example/passthrough", "", "");
        top.dddpeter.himate.config.DelegatingMcpToolProvider mcpProvider =
                mock(top.dddpeter.himate.config.DelegatingMcpToolProvider.class);

        org.springframework.beans.factory.ObjectProvider<dev.langchain4j.web.search.WebSearchTool> searchProvider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(searchProvider.getIfAvailable()).thenReturn(null);
        org.springframework.beans.factory.ObjectProvider<top.dddpeter.himate.memory.MemoryTools> memoryProvider =
                mock(org.springframework.beans.factory.ObjectProvider.class);
        when(memoryProvider.getIfAvailable()).thenReturn(null);

        top.dddpeter.himate.memory.UserMemoryStore userMemoryStore =
                mock(top.dddpeter.himate.memory.UserMemoryStore.class);
        when(userMemoryStore.userExists()).thenReturn(true);
        when(userMemoryStore.memoryExists()).thenReturn(true);
        when(userMemoryStore.readUser()).thenReturn("# 用户");
        when(userMemoryStore.readMemory()).thenReturn("- 记忆");

        SkillRegistry skillRegistry = mock(SkillRegistry.class);
        when(skillRegistry.list()).thenReturn(List.of());
        when(skillRegistry.active()).thenReturn(List.of());
        Mockito.lenient().when(skillRegistry.promptSection()).thenReturn("");

        top.dddpeter.himate.project.ProjectDocsReader projectDocs =
                mock(top.dddpeter.himate.project.ProjectDocsReader.class);
        Mockito.lenient().when(projectDocs.sectionFor(Mockito.<String>any())).thenReturn("");

        ModelProfileCatalog profileCatalog = mock(ModelProfileCatalog.class);
        when(profileCatalog.findById(Mockito.anyString())).thenReturn(null);

        return new AssistantRegistry(modelFactory, aiConfig, profileCatalog,
                mcpProvider,
                searchProvider, memoryProvider,
                userMemoryStore, mock(top.dddpeter.himate.memory.UserMemoryTools.class),
                projectDocs,
                skillRegistry, mock(SkillTools.class),
                mock(top.dddpeter.himate.tools.ShellTools.class),
                mock(top.dddpeter.himate.tools.FileTools.class),
                mock(top.dddpeter.himate.web.WebFetchTools.class),
                mock(top.dddpeter.himate.coupon.CouponTools.class),
                mock(FileChatMemoryStore.class),
                mock(top.dddpeter.himate.memory.MemoryCheckpointStore.class),
                mock(top.dddpeter.himate.memory.HistoryRecallTools.class),
                new MockEnvironment());
    }

    private top.dddpeter.himate.model.ModelProfile profile(String id) {
        var p = new top.dddpeter.himate.model.ModelProfile();
        p.setId(id);
        p.setName("档案" + id);
        p.setProtocol("openai");
        p.setApiKey("sk-test");
        p.setModel("test-model");
        return p;
    }

    @Test
    void defaultProfileUsesInjectedBeansAndCaches() {
        AssistantRegistry registry = newRegistry();
        HiMateAssistant a1 = registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT);
        assertNotNull(a1);
        HiMateAssistant a2 = registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT);
        assertSame(a1, a2);
        assertNotNull(registry.streamAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT));
    }

    @Test
    void customProfileBuildsItsOwnAssistant() {
        AssistantRegistry registry = newRegistry();
        var p = profile("p1");
        HiMateAssistant a1 = registry.syncAssistant("p1", p, AssistantRegistry.Family.CHAT);
        assertNotNull(a1);
        assertNotNull(registry.streamAssistant("p1", p, AssistantRegistry.Family.CHAT));
        assertNotNull(registry.syncAssistant("p1", p, AssistantRegistry.Family.RESEARCH));
    }

    @Test
    void invalidateForcesRebuild() {
        AssistantRegistry registry = newRegistry();
        HiMateAssistant a1 = registry.syncAssistant("p1", profile("p1"), AssistantRegistry.Family.CHAT);
        registry.invalidateProfile("p1");
        HiMateAssistant a2 = registry.syncAssistant("p1", profile("p1"), AssistantRegistry.Family.CHAT);
        assertNotSame(a1, a2);
        // 其余档案不受影响
        HiMateAssistant def1 = registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT);
        registry.invalidateProfile("p1");
        HiMateAssistant def2 = registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT);
        assertSame(def1, def2);
    }
}
