package top.dddpeter.himate.service;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;
import top.dddpeter.himate.config.AiConfig;
import top.dddpeter.himate.config.ModelFactory;
import top.dddpeter.himate.memory.FileChatMemoryStore;
import top.dddpeter.himate.skills.SkillRegistry;
import top.dddpeter.himate.skills.SkillTools;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * AssistantRegistry 单测：默认档案复用注入 Bean 且缓存命中、档案失效后重建。
 */
class AssistantRegistryTest {

    @SuppressWarnings("unchecked")
    private AssistantRegistry newRegistry() {
        return newRegistry(mock(dev.langchain4j.model.chat.ChatModel.class),
                mock(dev.langchain4j.model.chat.StreamingChatModel.class),
                mock(top.dddpeter.himate.config.DelegatingMcpToolProvider.class));
    }

    @SuppressWarnings("unchecked")
    private AssistantRegistry newRegistry(dev.langchain4j.model.chat.ChatModel chatModel,
                                          dev.langchain4j.model.chat.StreamingChatModel streamingModel,
                                          top.dddpeter.himate.config.DelegatingMcpToolProvider mcpProvider) {
        AiConfig aiConfig = mock(AiConfig.class);
        when(aiConfig.defaultProfile()).thenReturn(null);
        when(aiConfig.demoChatModel()).thenReturn(chatModel);
        when(aiConfig.demoStreamingChatModel()).thenReturn(streamingModel);
        ModelFactory modelFactory = new ModelFactory(aiConfig, "http://hqai.example/passthrough", "", "");
        FileChatMemoryStore memoryStore = mock(FileChatMemoryStore.class);
        when(memoryStore.getMessages(any())).thenReturn(List.of());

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
                memoryStore,
                mock(top.dddpeter.himate.memory.MemoryCheckpointStore.class),
                mock(top.dddpeter.himate.memory.HistoryRecallTools.class),
                new MockEnvironment());
    }

    /**
     * MCP 工具链路回归：CHAT 家族（同步 + 流式）发出的 ChatRequest 必须包含 MCP 工具。
     * 之前 CHAT 链路没挂 toolProvider，用户加了 MCP server 也无法被模型调用。
     */
    @Test
    void chatFamilyIncludesMcpToolsInRequest() {
        ToolProviderResult mcpResult = ToolProviderResult.builder()
                .add(ToolSpecification.builder().name("mcp__probe").description("mcp 探针").build(),
                        (req, mem) -> "ok")
                .build();
        top.dddpeter.himate.config.DelegatingMcpToolProvider mcpProvider =
                mock(top.dddpeter.himate.config.DelegatingMcpToolProvider.class);
        when(mcpProvider.provideTools(any(ToolProviderRequest.class))).thenReturn(mcpResult);

        List<ChatRequest> syncRequests = new CopyOnWriteArrayList<>();
        dev.langchain4j.model.chat.ChatModel chatModel = mock(dev.langchain4j.model.chat.ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenAnswer(inv -> {
            syncRequests.add(inv.getArgument(0));
            return ChatResponse.builder().aiMessage(AiMessage.from("ok")).build();
        });
        List<ChatRequest> streamRequests = new CopyOnWriteArrayList<>();
        dev.langchain4j.model.chat.StreamingChatModel streamingModel =
                mock(dev.langchain4j.model.chat.StreamingChatModel.class);
        doAnswer(inv -> {
            streamRequests.add(inv.getArgument(0));
            StreamingChatResponseHandler handler = inv.getArgument(1);
            handler.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("ok")).build());
            return null;
        }).when(streamingModel).chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));

        AssistantRegistry registry = newRegistry(chatModel, streamingModel, mcpProvider);

        registry.streamAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("hi", "s-stream")
                .onPartialResponse(s -> { })
                .onCompleteResponse(r -> { })
                .onError(e -> { })
                .start();
        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("hi", "s-sync");

        assertFalse(syncRequests.isEmpty(), "同步 CHAT 应发起模型请求");
        assertTrue(syncRequests.get(0).parameters().toolSpecifications().stream().anyMatch(t -> t.name().equals("mcp__probe")),
                "同步 CHAT 请求应包含 MCP 工具");
        assertFalse(streamRequests.isEmpty(), "流式 CHAT 应发起模型请求");
        assertTrue(streamRequests.get(0).parameters().toolSpecifications().stream().anyMatch(t -> t.name().equals("mcp__probe")),
                "流式 CHAT 请求应包含 MCP 工具");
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
