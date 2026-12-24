package top.dddpeter.himate.service.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import top.dddpeter.himate.config.AiConfig;
import top.dddpeter.himate.config.ModelFactory;
import top.dddpeter.himate.db.AgentTurnStore;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.TodoStore;
import top.dddpeter.himate.memory.FileChatMemoryStore;
import top.dddpeter.himate.service.AgentRoundTracker;
import top.dddpeter.himate.service.AgentTurnReconciler;
import top.dddpeter.himate.service.AssistantRegistry;
import top.dddpeter.himate.skills.SkillRegistry;
import top.dddpeter.himate.skills.SkillTools;
import top.dddpeter.himate.tools.TodoTools;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 崩溃/重启对账场景级评测（PLAN-DURABLE-IMPROVEMENTS P1-7，治 G7）。
 *
 * <p>与 {@link IntentEvalTest} 同款定位：场景级断言（非单点单测），但全程离线——
 * 「模型」由捕获出站请求的 mock ChatModel 扮演，评测的是 harness 的对账/读回行为，
 * 不依赖真实网关（真实 LLM 的端到端属于集成评测，不入单元门禁）。
 *
 * <ol>
 *   <li><b>场景一（崩溃挂审批）</b>：会话停在工具审批中（AWAITING_APPROVAL + PENDING）→
 *       进程重启对账 → 断言回合 INTERRUPTED、审批 EXPIRED、旧 confirmId 回执失活
 *       （重启后不可能凭旧授权把命令执行起来）→ 新回合出站请求无残留任务锚点。</li>
 *   <li><b>场景二（重启续跑）</b>：崩溃前 todo_write 落库 → 重启（新 Store 实例同一库）→
 *       记忆窗口已被压缩清空 → 续跑断言出站请求仍带【当前任务清单】——清单在库不在窗。</li>
 * </ol>
 */
class DurableReconcileEvalTest {

    @TempDir
    Path tempDir;

    private record Db(String url) {
    }

    private JdbcTemplate jdbc(String db) {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve(db).toAbsolutePath());
        return new JdbcTemplate(ds);
    }

    private AgentTurnStore turnStore(String db) {
        var jdbc = jdbc(db);
        DbConfig.initSchema(jdbc);
        return new AgentTurnStore(jdbc, new ObjectMapper());
    }

    private TodoStore todoStore(String db) {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve(db).toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new TodoStore(jdbc, new DataSourceTransactionManager(ds));
    }

    /** 把回合时间戳拨回 1 小时前：模拟上次进程遗留行（必然早于对账器构造时刻）。 */
    private void backdate(String db, String sessionId) {
        jdbc(db).update("UPDATE agent_turns SET updated_at = ? WHERE session_id = ?",
                System.currentTimeMillis() - 3600_000L, sessionId);
    }

    /**
     * 场景一：崩溃挂审批 → 重启对账 → 审批失效 + 旧回执不可复活 + 新回合零残留锚点。
     * 「模型拒绝执行」的确定性口径：HiMateService 只对 settleApproval==true 的回执执行命令，
     * 对账后旧 confirmId 匹配不到 PENDING 记录返回 false——授权不跨进程携带。
     */
    @Test
    void 场景一_崩溃挂审批_重启对账后审批失效且旧回执不可复活() {
        AgentTurnStore turnStore = turnStore("eval-crash.db");
        String turnId = turnStore.startTurn("s-crash", "跑构建并部署");
        turnStore.appendApproval(turnId, "c-crash", "shell", "部署前清理构建目录，需人工确认");
        turnStore.markAwaitingApproval(turnId);
        backdate("eval-crash.db", "s-crash");

        // 进程重启：对账器收口遗留回合
        new AgentTurnReconciler(turnStore).reconcileOnStartup();

        var turn = turnStore.latestInterrupted("s-crash", 24 * 3600_000L);
        assertTrue(turn.isPresent(), "遗留 AWAITING_APPROVAL 回合应被对账收口");
        assertEquals(1, turn.get().approvals().size(), "审批审计记录仍在");
        assertEquals(AgentTurnStore.APPROVAL_EXPIRED, turn.get().approvals().get(0).state(),
                "PENDING 审批随回合一并失效");
        assertFalse(turnStore.settleApproval("s-crash", "c-crash", AgentTurnStore.APPROVAL_APPROVED),
                "重启后旧 confirmId 回执必须失活（授权不跨进程携带）");
        assertNull(turnStore.findActiveBySession("s-crash"), "会话不再有活跃回合");

        // 对账后的新回合：出站请求不应带遗留任务锚点（目标是活跃回合的属性，回合已终）
        List<ChatRequest> requests = new CopyOnWriteArrayList<>();
        AssistantRegistry registry = newRegistry(requests, turnStore, null);
        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("继续刚才的部署", "s-crash");
        assertEquals(1, requests.size());
        String sys = requests.get(0).messages().get(0).toString();
        assertFalse(sys.contains("【当前任务】"), "对账后的遗留目标不应再注入任务锚点");
    }

    /** 场景二：崩溃前清单落库 → 重启重开库 + 压缩清窗 → 续跑出站请求仍带清单。 */
    @Test
    void 场景二_重启续跑_压缩清窗后清单仍随出站请求注入() {
        TodoStore todoStore = todoStore("eval-restart.db");
        todoStore.replace("s-restart", List.of(
                new TodoStore.TodoItem("修复登录缺陷", "completed", null),
                new TodoStore.TodoItem("回归测试", "in_progress", "high"),
                new TodoStore.TodoItem("发版", "pending", null)));

        // 重启模拟：新 Store 实例打开同一个库——清单在库不在内存
        TodoStore reopened = todoStore("eval-restart.db");
        assertEquals(3, reopened.find("s-restart").size(), "重启后清单仍在库里");

        // 记忆窗口已被压缩清空（memory store 恒空），续跑只能靠读回注入
        List<ChatRequest> requests = new CopyOnWriteArrayList<>();
        AssistantRegistry registry = newRegistry(requests, turnStore("eval-restart.db"),
                new TodoTools(reopened, new ObjectMapper()));
        registry.syncAssistant(AssistantRegistry.DEFAULT_PROFILE_ID, null, AssistantRegistry.Family.CHAT)
                .chat("继续", "s-restart");

        assertEquals(1, requests.size());
        String sys = requests.get(0).messages().get(0).toString();
        assertTrue(sys.contains("【当前任务清单"), "压缩清窗后清单应随出站请求注入: " + sys);
        assertTrue(sys.contains("[completed] 修复登录缺陷"), "已完成条目可见");
        assertTrue(sys.contains("[in_progress] 回归测试"), "进行中条目可见");
        assertTrue(sys.contains("（优先级:high）"), "优先级可见");
    }

    /** 捕获出站请求的 mock ChatModel + 真实 turnStore/todoTools 的 registry 组装（范式取自 AssistantRegistryTest）。 */
    @SuppressWarnings("unchecked")
    private AssistantRegistry newRegistry(List<ChatRequest> capturedRequests,
                                          AgentTurnStore turnStore,
                                          TodoTools todoTools) {
        dev.langchain4j.model.chat.ChatModel chatModel = mock(dev.langchain4j.model.chat.ChatModel.class);
        when(chatModel.chat(any(ChatRequest.class))).thenAnswer(inv -> {
            capturedRequests.add(inv.getArgument(0));
            return ChatResponse.builder().aiMessage(AiMessage.from("ok")).build();
        });
        AiConfig aiConfig = mock(AiConfig.class);
        when(aiConfig.defaultProfile()).thenReturn(null);
        when(aiConfig.demoChatModel()).thenReturn(chatModel);
        when(aiConfig.demoStreamingChatModel()).thenReturn(mock(dev.langchain4j.model.chat.StreamingChatModel.class));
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

        top.dddpeter.himate.service.ModelProfileCatalog profileCatalog =
                mock(top.dddpeter.himate.service.ModelProfileCatalog.class);
        when(profileCatalog.findById(Mockito.anyString())).thenReturn(null);

        SkillRegistry skillRegistry = mock(SkillRegistry.class);
        Mockito.lenient().when(skillRegistry.list()).thenReturn(List.of());
        Mockito.lenient().when(skillRegistry.active()).thenReturn(List.of());
        Mockito.lenient().when(skillRegistry.promptSection()).thenReturn("");

        return new AssistantRegistry(modelFactory,
                new top.dddpeter.himate.llm.LlmStreamCancellation(),
                aiConfig, profileCatalog,
                mock(top.dddpeter.himate.config.McpManager.class),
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
}
