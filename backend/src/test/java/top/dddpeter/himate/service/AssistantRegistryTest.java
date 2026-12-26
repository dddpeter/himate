package top.dddpeter.himate.service;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
        SkillRegistry skillRegistry = mock(SkillRegistry.class);
        Mockito.lenient().when(skillRegistry.active()).thenReturn(List.of());
        Mockito.lenient().when(skillRegistry.promptSection()).thenReturn("");
        return newRegistry(mock(dev.langchain4j.model.chat.ChatModel.class),
                mock(dev.langchain4j.model.chat.StreamingChatModel.class),
                mock(top.dddpeter.himate.config.McpManager.class),
                skillRegistry);
    }

    @SuppressWarnings("unchecked")
    private AssistantRegistry newRegistry(dev.langchain4j.model.chat.ChatModel chatModel,
                                          dev.langchain4j.model.chat.StreamingChatModel streamingModel,
                                          top.dddpeter.himate.config.McpManager mcpProvider,
                                          SkillRegistry skillRegistry) {
        top.dddpeter.himate.db.AgentTurnStore turnStore = mock(top.dddpeter.himate.db.AgentTurnStore.class);
        Mockito.lenient().when(turnStore.activeTaskGoal(Mockito.anyString())).thenReturn(null);
        return newRegistry(chatModel, streamingModel, mcpProvider, skillRegistry, turnStore);
    }

    @SuppressWarnings("unchecked")
    private AssistantRegistry newRegistry(dev.langchain4j.model.chat.ChatModel chatModel,
                                          dev.langchain4j.model.chat.StreamingChatModel streamingModel,
                                          top.dddpeter.himate.config.McpManager mcpProvider,
                                          SkillRegistry skillRegistry,
                                          top.dddpeter.himate.db.AgentTurnStore turnStore) {
        return newRegistry(chatModel, streamingModel, mcpProvider, skillRegistry, turnStore, null);
    }

    /** P0-1 读回注入用：可指定真实 TodoTools（其余 mock 与默认重载一致）。 */
    @SuppressWarnings("unchecked")
    private AssistantRegistry newRegistry(dev.langchain4j.model.chat.ChatModel chatModel,
                                          dev.langchain4j.model.chat.StreamingChatModel streamingModel,
                                          top.dddpeter.himate.config.McpManager mcpProvider,
                                          SkillRegistry skillRegistry,
                                          top.dddpeter.himate.db.AgentTurnStore turnStore,
                                          top.dddpeter.himate.tools.TodoTools todoTools) {
        AiConfig aiConfig = mock(AiConfig.class);
        when(aiConfig.defaultProfile()).thenReturn(null);
        when(aiConfig.demoChatModel()).thenReturn(chatModel);
        when(aiConfig.demoStreamingChatModel()).thenReturn(streamingModel);
        ModelFactory modelFactory = new ModelFactory(new top.dddpeter.himate.llm.LlmStreamCancellation(),
                aiConfig, null, null, "http://hqai.example/passthrough", "", "", true);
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

        top.dddpeter.himate.project.ProjectDocsReader projectDocs =
                mock(top.dddpeter.himate.project.ProjectDocsReader.class);
        Mockito.lenient().when(projectDocs.sectionFor(Mockito.<String>any())).thenReturn("");

        ModelProfileCatalog profileCatalog = mock(ModelProfileCatalog.class);
        when(profileCatalog.findById(Mockito.anyString())).thenReturn(null);

        return new AssistantRegistry(modelFactory,
                new top.dddpeter.himate.llm.LlmStreamCancellation(),
                aiConfig, profileCatalog,
                mcpProvider,
                null,
                null,
                searchProvider, memoryProvider,
                userMemoryStore, mock(top.dddpeter.himate.memory.UserMemoryTools.class),
                projectDocs,
                skillRegistry, mock(SkillTools.class),
                mock(top.dddpeter.himate.tools.ShellTools.class),
                mock(top.dddpeter.himate.tools.FileTools.class),
                mock(top.dddpeter.himate.tools.GitTools.class),
                mock(top.dddpeter.himate.tools.DocumentTools.class),
                todoTools != null ? todoTools : mock(top.dddpeter.himate.tools.TodoTools.class),
                mock(top.dddpeter.himate.web.WebFetchTools.class),
                mock(top.dddpeter.himate.tools.ImageTools.class),
                mock(top.dddpeter.himate.coupon.CouponTools.class),
                mock(top.dddpeter.himate.cron.CronTools.class),
                memoryStore,
                mock(top.dddpeter.himate.memory.MemoryCheckpointStore.class),
                mock(top.dddpeter.himate.memory.HistoryRecallTools.class),
                mock(AgentRoundTracker.class),
                new top.dddpeter.himate.config.AgentTuningSettings(
                        mock(top.dddpeter.himate.db.SessionMetaStore.class), 0.5, 0.2, 0.2, 0.0, 8, 15, 25, false),
                turnStore,
                mock(top.dddpeter.himate.chat.ChatModeService.class),
                mock(top.dddpeter.himate.db.SessionMetaStore.class),
                null,
                new MockEnvironment(),
                null);
    }

    /**
     * P0-1（G1 缺口）：todo_write 落库的清单随每轮出站请求注入 system——
     * 落库后新起一轮（记忆里没有清单原文），出站请求仍带【当前任务清单】；空清单零注入。
     */
    @Test
    void 落库清单随出站请求注入_空清单零注入() throws Exception {
        java.nio.file.Path tempDir = java.nio.file.Files.createTempDirectory("todo-inject");
        try {
            var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(
                    new org.sqlite.JDBC(), "jdbc:sqlite:" + tempDir.resolve("t.db"));
            var jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
            top.dddpeter.himate.db.DbConfig.initSchema(jdbc);
            var todoStore = new top.dddpeter.himate.db.TodoStore(
                    jdbc, new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
            top.dddpeter.himate.tools.TodoTools todoTools =
                    new top.dddpeter.himate.tools.TodoTools(todoStore, new com.fasterxml.jackson.databind.ObjectMapper());

            // 预置清单（模拟上一轮 todo_write 落库）
            todoStore.replace("s-todo", List.of(
                    new top.dddpeter.himate.db.TodoStore.TodoItem("第一步", "completed", null),
                    new top.dddpeter.himate.db.TodoStore.TodoItem("第二步", "in_progress", "high")));

            top.dddpeter.himate.db.AgentTurnStore turnStore = mock(top.dddpeter.himate.db.AgentTurnStore.class);
            Mockito.lenient().when(turnStore.activeTaskGoal(Mockito.anyString())).thenReturn(null);

            List<ChatRequest> requests = new CopyOnWriteArrayList<>();
            dev.langchain4j.model.chat.ChatModel chatModel = mock(dev.langchain4j.model.chat.ChatModel.class);
            Mockito.when(chatModel.chat(any(ChatRequest.class))).thenAnswer(inv -> {
                requests.add(inv.getArgument(0));
                return ChatResponse.builder().aiMessage(AiMessage.from("ok")).build();
            });

            AssistantRegistry registry = newRegistry(chatModel,
                    Mockito.mock(dev.langchain4j.model.chat.StreamingChatModel.class),
                    Mockito.mock(top.dddpeter.himate.config.McpManager.class),
                    skillRegistryForTest(), turnStore, todoTools);

            // 回合 1：清单非空 → system 带【当前任务清单】（memory store 是空的，注入不依赖记忆窗口）
            registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                    .chat("继续", "s-todo");
            assertEquals(1, requests.size());
            String sys = requests.get(0).messages().get(0).toString();
            assertTrue(sys.contains("【当前任务清单"), "落库清单应注入 system: " + sys);
            assertTrue(sys.contains("[in_progress] 第二步"), "清单内容可见");
            assertTrue(sys.contains("（优先级:high）"), "优先级可见");

            // 回合 2：清空清单 → 零注入（闲聊零噪音）
            todoStore.replace("s-todo", List.of());
            registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                    .chat("继续", "s-todo");
            assertEquals(2, requests.size());
            assertFalse(requests.get(1).messages().get(0).toString().contains("【当前任务清单"),
                    "空清单不应注入");
        } finally {
            try (var walk = java.nio.file.Files.walk(tempDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        java.nio.file.Files.delete(p);
                    } catch (Exception ignored) {
                        // 测试清理失败不影响结果
                    }
                });
            }
        }
    }

    /** chatFamily 测试用：带基础 stub 的 SkillRegistry mock。 */
    private SkillRegistry skillRegistryForTest() {
        SkillRegistry skillRegistry = mock(SkillRegistry.class);
        Mockito.lenient().when(skillRegistry.list()).thenReturn(List.of());
        Mockito.lenient().when(skillRegistry.active()).thenReturn(List.of());
        Mockito.lenient().when(skillRegistry.promptSection()).thenReturn("");
        return skillRegistry;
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
        top.dddpeter.himate.config.McpManager mcpManager = mcpManagerReturning(mcpResult);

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

        AssistantRegistry registry = newRegistry(chatModel, streamingModel, mcpManager, skillRegistryForTest());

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

    /** 测试辅助：mock 一个每次都返回给定工具结果的 McpManager。 */
    private top.dddpeter.himate.config.McpManager mcpManagerReturning(ToolProviderResult mcpResult) {
        top.dddpeter.himate.config.McpManager manager = mock(top.dddpeter.himate.config.McpManager.class);
        dev.langchain4j.service.tool.ToolProvider provider =
                mock(dev.langchain4j.service.tool.ToolProvider.class);
        when(provider.provideTools(any(ToolProviderRequest.class))).thenReturn(mcpResult);
        when(manager.provider()).thenReturn(provider);
        return manager;
    }

    /**
     * MCP 与内置工具同名时 MCP 优先：请求里的工具清单中该名字只出现一次，
     * 且规格（描述）来自 MCP 版本——内置版本被遮蔽，不再触发框架重名冲突异常。
     */
    @Test
    void mcpToolOverridesBuiltinToolWithSameName() {
        ToolProviderResult mcpResult = ToolProviderResult.builder()
                .add(ToolSpecification.builder().name("web_fetch").description("MCP 版网页抓取").build(),
                        (req, mem) -> "mcp-fetch")
                .build();
        top.dddpeter.himate.config.McpManager mcpManager = mcpManagerReturning(mcpResult);

        List<ChatRequest> requests = new CopyOnWriteArrayList<>();
        dev.langchain4j.model.chat.ChatModel chatModel = mock(dev.langchain4j.model.chat.ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenAnswer(inv -> {
            requests.add(inv.getArgument(0));
            return ChatResponse.builder().aiMessage(AiMessage.from("ok")).build();
        });

        AssistantRegistry registry = newRegistry(chatModel,
                mock(dev.langchain4j.model.chat.StreamingChatModel.class), mcpManager, skillRegistryForTest());
        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("hi", "s-override");

        assertFalse(requests.isEmpty(), "CHAT 应发起模型请求");
        var matches = requests.get(0).parameters().toolSpecifications().stream()
                .filter(t -> t.name().equals("web_fetch")).toList();
        assertEquals(1, matches.size(), "同名工具应只出现一次（内置被 MCP 遮蔽，不再重名冲突）");
        assertEquals("MCP 版网页抓取", matches.get(0).description(), "同名工具应是 MCP 版本的规格");
    }

    /**
     * 用户指定技能强制注入：绑定会话键表后，CHAT 请求的 system prompt
     * 必须包含技能全文；未命中的技能名静默跳过。
     */
    @Test
    void forcedSkillsAreInjectedIntoSystemPrompt() {
        List<ChatRequest> requests = new CopyOnWriteArrayList<>();
        dev.langchain4j.model.chat.ChatModel chatModel = mock(dev.langchain4j.model.chat.ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenAnswer(inv -> {
            requests.add(inv.getArgument(0));
            return ChatResponse.builder().aiMessage(AiMessage.from("ok")).build();
        });
        SkillRegistry skillRegistry = mock(SkillRegistry.class);
        when(skillRegistry.active()).thenReturn(List.of());
        Mockito.lenient().when(skillRegistry.promptSection()).thenReturn("");
        when(skillRegistry.loadBody("my-skill")).thenReturn("技能指令全文XYZ");
        // 未启用的技能：loadBody 返回 null
        Mockito.lenient().when(skillRegistry.loadBody("disabled-skill")).thenReturn(null);

        AssistantRegistry registry = newRegistry(chatModel,
                mock(dev.langchain4j.model.chat.StreamingChatModel.class),
                mock(top.dddpeter.himate.config.McpManager.class),
                skillRegistry);

        registry.bindForcedSkills("s-forced", List.of("my-skill", "disabled-skill"));
        try {
            registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                    .chat("hi", "s-forced");
        } finally {
            registry.unbindForcedSkills("s-forced");
        }

        assertFalse(requests.isEmpty(), "CHAT 应发起模型请求");
        String systemText = requests.get(0).messages().stream()
                .filter(m -> m instanceof SystemMessage)
                .map(m -> ((SystemMessage) m).text())
                .collect(java.util.stream.Collectors.joining("\n"));
        assertTrue(systemText.contains("用户指定技能"), "system prompt 应含指定技能段落标题");
        assertTrue(systemText.contains("技能指令全文XYZ"), "system prompt 应注入启用技能的全文");
        assertFalse(systemText.contains("disabled-skill"), "未启用的技能名不应注入");
    }

    /**
     * 强制注入必须线程无关（流式 agent 循环第 2+ 轮的请求构建跑在 HTTP 回调线程上，
     * ThreadLocal 在那里不可见——旧 ThreadLocal 实现技能从第 2 轮起静默丢失）。
     * 回归口径：在**另一个线程**上构建同会话请求，system prompt 仍须携带技能全文；解绑后不再携带。
     */
    @Test
    void forcedSkillsSurviveRequestBuildingOnOtherThreads() throws Exception {
        List<ChatRequest> requests = new CopyOnWriteArrayList<>();
        dev.langchain4j.model.chat.ChatModel chatModel = mock(dev.langchain4j.model.chat.ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenAnswer(inv -> {
            requests.add(inv.getArgument(0));
            return ChatResponse.builder().aiMessage(AiMessage.from("ok")).build();
        });
        SkillRegistry skillRegistry = mock(SkillRegistry.class);
        when(skillRegistry.active()).thenReturn(List.of());
        Mockito.lenient().when(skillRegistry.promptSection()).thenReturn("");
        when(skillRegistry.loadBody("my-skill")).thenReturn("技能指令全文XYZ");

        AssistantRegistry registry = newRegistry(chatModel,
                mock(dev.langchain4j.model.chat.StreamingChatModel.class),
                mock(top.dddpeter.himate.config.McpManager.class),
                skillRegistry);

        registry.bindForcedSkills("s-thread", List.of("my-skill"));
        try {
            java.util.concurrent.ExecutorService callbackThread = java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                // 模拟回调线程：无 ThreadLocal 绑定的线程上构建请求
                callbackThread.submit(() -> registry
                        .syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                        .chat("round2", "s-thread")).get();
            } finally {
                callbackThread.shutdownNow();
            }
            assertFalse(requests.isEmpty(), "回调线程应发起模型请求");
            String systemText = requests.get(0).messages().stream()
                    .filter(m -> m instanceof SystemMessage)
                    .map(m -> ((SystemMessage) m).text())
                    .collect(java.util.stream.Collectors.joining("\n"));
            assertTrue(systemText.contains("技能指令全文XYZ"),
                    "回调线程上构建的请求也必须携带指定技能全文（第 2+ 轮不可丢失）");
        } finally {
            registry.unbindForcedSkills("s-thread");
        }
        // 解绑后同会话再发：不再注入
        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("round3", "s-thread");
        String afterUnbind = requests.get(requests.size() - 1).messages().stream()
                .filter(m -> m instanceof SystemMessage)
                .map(m -> ((SystemMessage) m).text())
                .collect(java.util.stream.Collectors.joining("\n"));
        assertFalse(afterUnbind.contains("技能指令全文XYZ"), "解绑后不应再注入技能全文");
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

    /**
     * 生成中插话：injectInterjection 后出站请求尾部追加插话 UserMessage（原文，前缀由
     * HiMateService 注入时添加）；clearInterjections 后不再携带（流收尾清理语义）。
     */
    @Test
    void interjectionIsAppendedToOutgoingRequestAndCleared() {
        List<ChatRequest> requests = new CopyOnWriteArrayList<>();
        dev.langchain4j.model.chat.ChatModel chatModel = Mockito.mock(dev.langchain4j.model.chat.ChatModel.class);
        Mockito.when(chatModel.chat(Mockito.any(ChatRequest.class))).thenAnswer(inv -> {
            requests.add(inv.getArgument(0));
            return ChatResponse.builder().aiMessage(AiMessage.from("ok")).build();
        });

        AssistantRegistry registry = newRegistry(chatModel,
                Mockito.mock(dev.langchain4j.model.chat.StreamingChatModel.class),
                Mockito.mock(top.dddpeter.himate.config.McpManager.class),
                skillRegistryForTest());

        registry.injectInterjection("s-interject", "补充：优先看续航数据");
        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("hi", "s-interject");

        assertFalse(requests.isEmpty(), "CHAT 应发起模型请求");
        var messages = requests.get(0).messages();
        var last = messages.get(messages.size() - 1);
        assertTrue(last instanceof dev.langchain4j.data.message.UserMessage,
                "插话应以 UserMessage 追加在请求尾部");
        String text = ((dev.langchain4j.data.message.UserMessage) last).singleText();
        assertTrue(text.contains("补充：优先看续航数据"), "插话正文应完整携带");

        registry.clearInterjections("s-interject");
        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("again", "s-interject");
        var after = requests.get(1).messages();
        // 方案 A（PLAN-INTERJECT-MEMORY-PERSIST）：插话已写入记忆，第二次请求由框架从记忆带入——
        // 出站请求尾部不再由 transformer 追加（consumed 已置位），但记忆里的那条仍在历史中
        long tailAppends = after.stream().filter(m -> m instanceof dev.langchain4j.data.message.UserMessage
                        && ((dev.langchain4j.data.message.UserMessage) m).singleText().contains("补充：优先看续航数据"))
                .count();
        assertEquals(1, tailAppends, "清理后插话只以记忆历史形式存在一份，transformer 不再重复追加");
    }

    /**
     * 方案 A（PLAN-INTERJECT-MEMORY-PERSIST）：插话经 transformer 注入出站请求的同时写入会话记忆——
     * 此前只挂出站尾部一轮，模型口头答应后第 3 轮起插话从上下文蒸发。写入后插话成为真实
     * user message，后续每轮可见、压缩按正常消息折叠。
     */
    @Test
    void interjectionIsPersistedIntoChatMemory() {
        dev.langchain4j.model.chat.ChatModel chatModel = Mockito.mock(dev.langchain4j.model.chat.ChatModel.class);
        Mockito.when(chatModel.chat(Mockito.any(ChatRequest.class)))
                .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("ok")).build());

        AssistantRegistry registry = newRegistry(chatModel,
                Mockito.mock(dev.langchain4j.model.chat.StreamingChatModel.class),
                Mockito.mock(top.dddpeter.himate.config.McpManager.class),
                skillRegistryForTest());

        registry.injectInterjection("s-mem", "别改 A 文件，改 B");
        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("帮我改 A 文件", "s-mem");

        var memory = registry.memoryFor("s-mem", null);
        var persisted = memory.messages().stream()
                .filter(m -> m instanceof dev.langchain4j.data.message.UserMessage)
                .map(m -> ((dev.langchain4j.data.message.UserMessage) m).singleText())
                .filter(t -> t.contains("别改 A 文件，改 B"))
                .count();
        assertEquals(1, persisted, "插话应作为真实 user message 写入会话记忆");
    }

    /** 方案 A：同一插话不重复写入记忆（consumed 置位后第二轮不再追加）。 */
    @Test
    void interjectionIsWrittenToMemoryOnlyOnce() {
        dev.langchain4j.model.chat.ChatModel chatModel = Mockito.mock(dev.langchain4j.model.chat.ChatModel.class);
        Mockito.when(chatModel.chat(Mockito.any(ChatRequest.class)))
                .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("ok")).build());

        AssistantRegistry registry = newRegistry(chatModel,
                Mockito.mock(dev.langchain4j.model.chat.StreamingChatModel.class),
                Mockito.mock(top.dddpeter.himate.config.McpManager.class),
                skillRegistryForTest());

        registry.injectInterjection("s-mem-once", "只写一次");
        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("第一轮", "s-mem-once");
        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("第二轮", "s-mem-once");

        var memory = registry.memoryFor("s-mem-once", null);
        var count = memory.messages().stream()
                .filter(m -> m instanceof dev.langchain4j.data.message.UserMessage)
                .map(m -> ((dev.langchain4j.data.message.UserMessage) m).singleText())
                .filter(t -> t.contains("只写一次"))
                .count();
        assertEquals(1, count, "同一插话在记忆里只有一份，不随轮次重复追加");
    }

    /** 方案 A：记忆窗口不存在（TTL 清理/测试环境）时静默跳过，不炸回合。 */
    @Test
    void interjectionMemoryWriteSkipsWhenMemoryAbsent() {
        AssistantRegistry registry = newRegistry();
        // 不调用 memoryFor → memoryStore 里无该会话窗口；transformer 里 memory == null 分支
        assertTrue(registry.injectInterjection("s-no-mem", "无记忆窗口"), "注入受理");
        assertTrue(registry.hasUnconsumedInterjections("s-no-mem"), "未消费前应为 true");
    }

    /**
     * 未送达插话语义：模型真正看到（transformer 追加进出站请求）的插话 drain 时不返回；
     * 从未被追加（最终作答轮注入、没有下一轮）的插话 drain 时原样返回且队列清空。
     * 这是流收尾 interjection_undelivered 事件的判定依据。
     */
    @Test
    void drainReturnsOnlyInterjectionsNeverSeenByModel() {
        dev.langchain4j.model.chat.ChatModel chatModel = Mockito.mock(dev.langchain4j.model.chat.ChatModel.class);
        Mockito.when(chatModel.chat(Mockito.any(ChatRequest.class)))
                .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("ok")).build());

        AssistantRegistry registry = newRegistry(chatModel,
                Mockito.mock(dev.langchain4j.model.chat.StreamingChatModel.class),
                Mockito.mock(top.dddpeter.himate.config.McpManager.class),
                skillRegistryForTest());

        // 条目 A：经一次 chat 出站，transformer 追加 → 模型已看到
        registry.injectInterjection("s-drain", "模型应该看到我");
        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("hi", "s-drain");
        // 条目 B：带票据注入，从未出站（模拟最终作答轮注入后流即收尾）
        registry.injectInterjection("s-drain", "ij-ticket-b", "模型从未看到我");

        var unconsumed = registry.drainUnconsumedInterjections("s-drain");
        assertEquals(1, unconsumed.size(), "drain 只返回从未到达模型的插话");
        assertEquals("ij-ticket-b", unconsumed.get(0).id(), "未送达插话携带受理时的票据 id");
        assertEquals("模型从未看到我", unconsumed.get(0).text(), "未送达插话携带用户原文");
        assertTrue(registry.drainUnconsumedInterjections("s-drain").isEmpty(), "drain 后队列清空（幂等）");
    }

    /**
     * 票据制（PLAN-INTERJECT-TICKET）：同文本两条插话各持独立票据，drain 各归各返回——
     * 前端按 id 对账后，未送达标记与补发摘气泡不再按文本误伤另一条。
     */
    @Test
    void drainReturnsEachTicketForSameTextInterjections() {
        AssistantRegistry registry = newRegistry();

        // 带票据重载（id, text）：同文本两条插话各持独立票据
        assertTrue(registry.injectInterjection("s-same", "ij-a", "补一句"), "第一条受理");
        assertTrue(registry.injectInterjection("s-same", "ij-b", "补一句"), "第二条受理");

        var unconsumed = registry.drainUnconsumedInterjections("s-same");
        assertEquals(2, unconsumed.size(), "同文本两条未消费插话各自返回");
        assertEquals(java.util.Set.of("ij-a", "ij-b"),
                unconsumed.stream().map(AssistantRegistry.UndeliveredInterjection::id)
                        .collect(java.util.stream.Collectors.toSet()),
                "票据 id 一一对应，不按文本合并");
    }

    /**
     * 方案 C（PLAN-INTERJECT-MEMORY-PERSIST）收尾判定：hasUnconsumedInterjections 只认
     * 「从未到达模型的用户插话」。system 引导类来源当前无公开注入入口（InterjectionEntry.system
     * 字段预留），该分支由 drainUnconsumedInterjections 的 system 语义间接保证——待入口补齐后补测。
     */

    /** 方案 C：全部插话已消费（模型已看到）时返回 false——不触发续跑。 */
    @Test
    void hasUnconsumedReturnsFalseWhenAllConsumed() {
        dev.langchain4j.model.chat.ChatModel chatModel = Mockito.mock(dev.langchain4j.model.chat.ChatModel.class);
        Mockito.when(chatModel.chat(Mockito.any(ChatRequest.class)))
                .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("ok")).build());

        AssistantRegistry registry = newRegistry(chatModel,
                Mockito.mock(dev.langchain4j.model.chat.StreamingChatModel.class),
                Mockito.mock(top.dddpeter.himate.config.McpManager.class),
                skillRegistryForTest());

        registry.injectInterjection("s-consumed", "模型会看到我");
        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("hi", "s-consumed");

        assertFalse(registry.hasUnconsumedInterjections("s-consumed"), "全部消费后不应触发续跑");
    }

    /** 方案 C：从未出站的插话（最终作答轮注入）返回 true——触发续跑。 */
    @Test
    void hasUnconsumedReturnsTrueForNeverSentInterjection() {
        AssistantRegistry registry = newRegistry();
        registry.injectInterjection("s-never", "ij-never", "模型从未看到");
        assertTrue(registry.hasUnconsumedInterjections("s-never"), "未消费插话应触发续跑");
    }

    /**
     * 插话闸门（KNOWN-ISSUE-INTERJECT-TAIL-RACE）：收尾序进入摘队列阶段后（闸门已关），
     * 迟到插话被 injectInterjection 拒绝——闸门前通过者照常入队。这是「准入通过但被
     * 收尾摘队列静默吞掉」竞态窗口的后端根治点。生产语义：HiMateService.interject 先
     * 查 hub 准入（无流 NO_ACTIVE_STREAM），闸门只拦「hub 尚在、收尾已开始」的窗口。
     */
    @Test
    void interjectionGateBlocksInjectionsAfterFinaleStarted() {
        AssistantRegistry registry = newRegistry();

        // 开闸（新流开工）
        registry.openInterjectionGate("s-gate");
        assertTrue(registry.injectInterjection("s-gate", "流中插话"), "闸门开启时注入放行");

        // 关闸（收尾摘队列：先关闸再 drain）
        assertTrue(registry.closeInterjectionGate("s-gate"), "首次关闸 CAS 成功");
        assertFalse(registry.injectInterjection("s-gate", "迟到插话"), "关闸后迟到插话被拒（不再被收尾静默吞掉）");
        assertFalse(registry.closeInterjectionGate("s-gate"), "重复关闸幂等返回 false");

        // 摘条目后同语义（真死流——无流由调用方 hub 准入拦，registry 侧放行语义保持）
        registry.removeInterjectionGate("s-gate");
        assertTrue(registry.injectInterjection("s-gate", "无流插话"), "条目摘除后 registry 放行（hub 准入在调用方）");

        // 新流开工重置闸门：可注入
        registry.openInterjectionGate("s-gate");
        assertTrue(registry.injectInterjection("s-gate", "新流插话"), "开新流后闸门重置，注入放行");
    }

    @Test
    void 任务锚点随出站请求注入_无活跃回合零注入() {
        // PLAN-CONTEXT-ANCHOR L3：活跃回合的任务链目标每轮随出站 system 注入——
        // 记忆窗口里的一切驱逐（硬裁/压缩/占位降级）都动不到它；无活跃回合零注入（闲聊零噪音）。
        // 时间线图事故：目标只活在第一条 user 消息里，一次硬裁就蒸发。
        java.util.concurrent.atomic.AtomicReference<String> goal =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        top.dddpeter.himate.db.AgentTurnStore turnStore =
                Mockito.mock(top.dddpeter.himate.db.AgentTurnStore.class);
        Mockito.when(turnStore.activeTaskGoal(Mockito.anyString()))
                .thenAnswer(inv -> goal.get());

        List<ChatRequest> requests = new CopyOnWriteArrayList<>();
        dev.langchain4j.model.chat.ChatModel chatModel = Mockito.mock(dev.langchain4j.model.chat.ChatModel.class);
        Mockito.when(chatModel.chat(Mockito.any(ChatRequest.class))).thenAnswer(inv -> {
            requests.add(inv.getArgument(0));
            return ChatResponse.builder().aiMessage(AiMessage.from("ok")).build();
        });

        AssistantRegistry registry = newRegistry(chatModel,
                Mockito.mock(dev.langchain4j.model.chat.StreamingChatModel.class),
                Mockito.mock(top.dddpeter.himate.config.McpManager.class),
                skillRegistryForTest(), turnStore);

        // 回合 1：无活跃目标（goal=null）→ 出站请求不带【当前任务】
        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("你好", "s-anchor");
        assertEquals(1, requests.size());
        assertFalse(requests.get(0).messages().get(0).toString().contains("【当前任务】"),
                "无活跃回合不应注入任务锚点: " + requests.get(0).messages().get(0));

        // 回合 2：模拟活跃回合带着继承目标 → 同一 assistant 的出站请求立刻带上锚点
        goal.set("画一张本软件开发历程的时间线图");
        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("继续", "s-anchor");
        assertEquals(2, requests.size());
        String sys = requests.get(1).messages().get(0).toString();
        assertTrue(sys.contains("【当前任务】"), "活跃回合应注入任务锚点: " + sys);
        assertTrue(sys.contains("画一张本软件开发历程的时间线图"), "锚点应带目标原文");
        assertTrue(sys.contains("勿偏离"), "锚点应带收敛指引");
    }

    @Test
    void sessionProfileResolutionFallsBackToDefault() {
        var catalog = mock(top.dddpeter.himate.service.ModelProfileCatalog.class);
        var p1 = new top.dddpeter.himate.model.ModelProfile();
        p1.setId("p1");
        Mockito.lenient().when(catalog.findById("p1")).thenReturn(p1);
        var fallback = new top.dddpeter.himate.model.ModelProfile();
        fallback.setId("default");

        assertSame(fallback, AssistantRegistry.resolveSessionProfile(null, catalog, fallback), "null 回默认");
        assertSame(fallback, AssistantRegistry.resolveSessionProfile("default", catalog, fallback), "\"default\" 回默认");
        assertSame(fallback, AssistantRegistry.resolveSessionProfile("gone", catalog, fallback), "未知 id 回默认");
        assertSame(fallback, AssistantRegistry.resolveSessionProfile("p1", null, fallback), "目录缺失回默认");
        assertSame(p1, AssistantRegistry.resolveSessionProfile("p1", catalog, fallback), "会话档案命中");
    }

    /**
     * 删会话必须同步清掉 profileIdBySession 绑定（I-1 回归钉）。
     * cleanupExpiredMemory 的遍历源是 memoryLastAccess，删会话后 lastAccess 条目已删，
     * 残留的档案绑定永远不会被 TTL 清理遍历到 —— 每删一个会话漏一条 String→String。
     */
    @Test
    void clearSessionDropsSessionProfileBinding() throws Exception {
        dev.langchain4j.model.chat.ChatModel chatModel = mock(dev.langchain4j.model.chat.ChatModel.class);
        Mockito.lenient().when(chatModel.chat(any(ChatRequest.class))).thenAnswer(inv ->
                ChatResponse.builder().aiMessage(AiMessage.from("ok")).build());

        AssistantRegistry registry = newRegistry(chatModel,
                Mockito.mock(dev.langchain4j.model.chat.StreamingChatModel.class),
                Mockito.mock(top.dddpeter.himate.config.McpManager.class),
                skillRegistryForTest());

        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("你好", "s-leak");
        assertTrue(profileIdBindings(registry).containsKey("s-leak"), "聊天后应登记会话档案绑定");

        registry.clearSession("s-leak");
        assertFalse(profileIdBindings(registry).containsKey("s-leak"),
                "删会话应同步清掉档案绑定（TTL 清理遍历不到它，残留即无上界泄漏）");
    }

    @SuppressWarnings("unchecked")
    private static java.util.Map<String, String> profileIdBindings(AssistantRegistry registry) throws Exception {
        java.lang.reflect.Field field = AssistantRegistry.class.getDeclaredField("profileIdBySession");
        field.setAccessible(true);
        return (java.util.Map<String, String>) field.get(registry);
    }

    /**
     * 回归（2026-12-24，顶栏上下文占用显示 0 事故）：TTL 清理不能清掉<b>仍在读取记忆</b>的会话。
     *
     * <p>事实链：memoryLastAccess 只在请求入口刷新，长任务（几十次工具循环）整回合不刷新 →
     * 30 分钟 TTL 一到清掉正在使用的记忆 → contextTokens() 恒返回 0 → 前端「占用未知」。
     * 修法是判活跃时取「入口时间」与「记忆最后读取时间」的较晚者；本用例把入口时间拨到 2 小时前，
     * 但让记忆刚被读过（= 这一跳正在发请求），验证它会活下来。
     */
    @Test
    void cleanupSkipsSessionStillReadingMemory() throws Exception {
        dev.langchain4j.model.chat.ChatModel chatModel = mock(dev.langchain4j.model.chat.ChatModel.class);
        Mockito.lenient().when(chatModel.chat(any(ChatRequest.class))).thenAnswer(inv ->
                ChatResponse.builder().aiMessage(AiMessage.from("ok")).build());
        AssistantRegistry registry = newRegistry(chatModel,
                Mockito.mock(dev.langchain4j.model.chat.StreamingChatModel.class),
                Mockito.mock(top.dddpeter.himate.config.McpManager.class),
                skillRegistryForTest());

        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("你好", "s-active");
        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("你好", "s-idle");
        assertTrue(registry.contextTokens("s-active") > 0, "前提：记忆已建、占用可读");

        // 模拟长任务：入口时间早已超过 TTL，但 s-active 此刻仍在读记忆（工具循环下一跳）
        long stale = System.currentTimeMillis() - 2 * 60 * 60 * 1000L;
        lastAccessMap(registry).put("s-active", stale);
        lastAccessMap(registry).put("s-idle", stale);
        // s-idle 的读取打点也要拨回过去，否则它刚聊完的读取时间同样算「在用」
        setLastReadAt(registry, "s-idle", stale);
        memoryOf(registry, "s-active").messages();

        cleanupExpiredMemory(registry);

        assertTrue(registry.contextTokens("s-active") > 0,
                "仍在读取记忆的会话不得被 TTL 清掉——否则顶栏占用显示 0");
        assertEquals(0, registry.contextTokens("s-idle"),
                "既没入口访问也没在读取的会话照常回收，泄漏面不变");
    }

    /** 读取打点不能变成永久免死：停读之后超 TTL，下一轮清理必须回收。 */
    @Test
    void cleanupReclaimsSessionAfterReadingStops() throws Exception {
        dev.langchain4j.model.chat.ChatModel chatModel = mock(dev.langchain4j.model.chat.ChatModel.class);
        Mockito.lenient().when(chatModel.chat(any(ChatRequest.class))).thenAnswer(inv ->
                ChatResponse.builder().aiMessage(AiMessage.from("ok")).build());
        AssistantRegistry registry = newRegistry(chatModel,
                Mockito.mock(dev.langchain4j.model.chat.StreamingChatModel.class),
                Mockito.mock(top.dddpeter.himate.config.McpManager.class),
                skillRegistryForTest());
        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("你好", "s-done");
        assertTrue(registry.contextTokens("s-done") > 0);

        // 回合进行中：刚读过，入口时间虽旧也保活
        lastAccessMap(registry).put("s-done",
                System.currentTimeMillis() - 2 * 60 * 60 * 1000L);
        memoryOf(registry, "s-done").messages();
        cleanupExpiredMemory(registry);
        assertTrue(registry.contextTokens("s-done") > 0, "读取期间的会话应保留");

        // 回合结束：读取时间也拨回过去，下一轮清理就该回收
        lastAccessMap(registry).put("s-done",
                System.currentTimeMillis() - 2 * 60 * 60 * 1000L);
        setLastReadAt(registry, "s-done", System.currentTimeMillis() - 2 * 60 * 60 * 1000L);
        cleanupExpiredMemory(registry);
        assertEquals(0, registry.contextTokens("s-done"), "回合结束后照常回收，不能永久免死");
    }

    @SuppressWarnings("unchecked")
    private static top.dddpeter.himate.memory.AutoCompactingChatMemory memoryOf(
            AssistantRegistry registry, String sessionId) throws Exception {
        java.lang.reflect.Field field = AssistantRegistry.class.getDeclaredField("memoryStore");
        field.setAccessible(true);
        var store = (java.util.Map<String, top.dddpeter.himate.memory.AutoCompactingChatMemory>)
                field.get(registry);
        return store.get(sessionId);
    }

    private static void setLastReadAt(AssistantRegistry registry, String sessionId, long value)
            throws Exception {
        var memory = memoryOf(registry, sessionId);
        java.lang.reflect.Field f = top.dddpeter.himate.memory.AutoCompactingChatMemory.class
                .getDeclaredField("lastReadAt");
        f.setAccessible(true);
        f.setLong(memory, value);
    }

    @SuppressWarnings("unchecked")
    private static java.util.Map<String, Long> lastAccessMap(AssistantRegistry registry) throws Exception {
        java.lang.reflect.Field field = AssistantRegistry.class.getDeclaredField("memoryLastAccess");
        field.setAccessible(true);
        return (java.util.Map<String, Long>) field.get(registry);
    }

    private static void cleanupExpiredMemory(AssistantRegistry registry) throws Exception {
        java.lang.reflect.Method m = AssistantRegistry.class.getDeclaredMethod("cleanupExpiredMemory");
        m.setAccessible(true);
        m.invoke(registry);
    }

    // ==================== 媒体回合补写会话记忆（2026-12-25 上下文断裂事故） ====================

    /**
     * 媒体链路不过 LLM、不产生 UserMessage/AiMessage —— 不显式补写，模型下一轮完全看不到
     * 「刚才生成过图」（实测它答「我这轮没生成任何图片」，然后去翻折叠摘要里的旧事）。
     */
    @Test
    void 媒体回合补写记忆_用户请求与结论都进窗口() throws Exception {
        AssistantRegistry registry = newRegistry();
        int written = registry.appendTurnToMemory("s-media",
                "用这个模型生成图片试试", "已为你生成图片\n\n[image](/files/x.png)");
        assertEquals(2, written, "一条用户请求 + 一条结论");

        var messages = memoryOf(registry, "s-media").messages();
        String all = messages.stream()
                .map(m -> m instanceof dev.langchain4j.data.message.UserMessage u
                        ? u.singleText()
                        : m instanceof AiMessage a ? a.text() : "")
                .reduce("", (x, y) -> x + "\n" + y);
        assertTrue(all.contains("用这个模型生成图片试试"), "用户请求必须进窗口");
        assertTrue(all.contains("已为你生成图片"), "结论必须进窗口，否则下轮否认生成过");
        assertTrue(all.contains("/files/x.png"), "产物链接必须进窗口，否则模型答不出图在哪");
        assertTrue(all.contains(AssistantRegistry.MEDIA_MEMORY_AI_PREFIX),
                "结论带系统播报前缀，避免模型把它当自己的自由回复改写");
    }

    @Test
    void 媒体回合补写记忆_超长请求与结论按上限截断() throws Exception {
        AssistantRegistry registry = newRegistry();
        String longUser = "画".repeat(AssistantRegistry.MEDIA_MEMORY_USER_CHARS + 500);
        String longAi = "已".repeat(AssistantRegistry.MEDIA_MEMORY_AI_CHARS + 500);
        registry.appendTurnToMemory("s-long", longUser, longAi);

        var messages = memoryOf(registry, "s-long").messages();
        var user = messages.stream()
                .filter(m -> m instanceof dev.langchain4j.data.message.UserMessage)
                .map(m -> ((dev.langchain4j.data.message.UserMessage) m).singleText())
                .findFirst().orElseThrow();
        var ai = messages.stream()
                .filter(m -> m instanceof AiMessage)
                .map(m -> ((AiMessage) m).text())
                .findFirst().orElseThrow();
        assertTrue(user.length() <= AssistantRegistry.MEDIA_MEMORY_USER_CHARS + 1,
                "用户请求超上限截断（防长 prompt 撑窗口）");
        assertTrue(ai.length() <= AssistantRegistry.MEDIA_MEMORY_AI_CHARS
                        + AssistantRegistry.MEDIA_MEMORY_AI_PREFIX.length() + 1,
                "结论超上限截断");
    }

    @Test
    void 媒体回合补写记忆_空文本与空会话不写() throws Exception {
        AssistantRegistry registry = newRegistry();
        assertEquals(0, registry.appendTurnToMemory("s-empty", null, ""), "全空不写");
        assertEquals(0, registry.appendTurnToMemory(null, "请求", "结论"), "无会话不写");
        assertEquals(0, registry.appendTurnToMemory("  ", "请求", "结论"), "空白会话不写");
        assertEquals(0, registry.appendTurnToMemory("s-blank", "   ", "  "), "空白文本不写");
    }

    @Test
    void 媒体回合补写记忆_只有结论也能记录() throws Exception {
        // 用户直发的空消息（如「只传文件不打字」场景的媒体回退）也要让下轮知道发生过生成
        AssistantRegistry registry = newRegistry();
        assertEquals(1, registry.appendTurnToMemory("s-only-ai", null, "已为你生成图片"));
        assertEquals(1, memoryOf(registry, "s-only-ai").messages().size());
    }

    /**
     * 记忆窗口每轮重放给上游，明文 Key 落进去等于持续外发——落盘前必须脱敏。
     * 事故原句（2026-12-25）就是把 sk-hqpk-… 整串贴进对话的。
     */
    @Test
    void 媒体回合补写记忆_明文密钥脱敏后落盘() throws Exception {
        AssistantRegistry registry = newRegistry();
        String key = "sk-hqpk-Z2IrVEs3NER1RW5MUXpBOS9SWWt6VytSOWpjM2JBWFBIc01DTjc2";
        registry.appendTurnToMemory("s-secret",
                key + " 用这个模型生成图片", "已为你生成图片");

        String stored = memoryOf(registry, "s-secret").messages().stream()
                .map(m -> m instanceof dev.langchain4j.data.message.UserMessage u
                        ? u.singleText() : "")
                .reduce("", String::concat);
        assertFalse(stored.contains("Z2IrVEs3NER1RW5MUXpBOS9"),
                "密钥正文不得落进记忆窗口，实际: " + stored);
        assertTrue(stored.contains("已脱敏"), "替换为脱敏占位");
        assertTrue(stored.contains("用这个模型生成图片"), "脱敏不损伤语义上下文");
    }

    @Test
    void 密钥脱敏_覆盖常见形态且不误伤正常文本() {
        assertAll(
                () -> assertFalse(AssistantRegistry.redactSecrets(
                                "sk-abcdefghijklmnopqrstuvwx").contains("abcdefghij"),
                        "sk- 形态脱敏"),
                () -> assertFalse(AssistantRegistry.redactSecrets(
                                "Authorization: Bearer abcdefghijklmnop123456").contains("abcdefghijklmnop"),
                        "Bearer 形态脱敏"),
                () -> assertEquals("帮我画一张日落海滩",
                        AssistantRegistry.redactSecrets("帮我画一张日落海滩"),
                        "普通文本不误伤"),
                () -> assertEquals("skeleton 是骨架屏",
                        AssistantRegistry.redactSecrets("skeleton 是骨架屏"),
                        "skeleton 不是密钥（无 sk- 前缀）"),
                () -> assertEquals("", AssistantRegistry.redactSecrets(null)));
    }
}
