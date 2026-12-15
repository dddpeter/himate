package top.dddpeter.himate.llm;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.anthropic.AnthropicTokenUsage;
import dev.langchain4j.model.chat.listener.ChatModelErrorContext;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;
import dev.langchain4j.model.openai.OpenAiTokenUsage;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.LlmUsageStatsStore;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link LlmCallLogListener} 契约：日志失败绝不上抛（拖垮聊天链路）、attributes 缺失时静默降级。 */
class LlmCallLogListenerTest {

    private final LlmCallLogListener listener = new LlmCallLogListener("p1", "openai");

    @Test
    void 正常链路完整记录不抛异常() {
        Map<Object, Object> attributes = new HashMap<>();
        ChatRequest request = request();
        listener.onRequest(new ChatModelRequestContext(request, provider(), attributes));
        ChatResponse response = ChatResponse.builder()
                .aiMessage(AiMessage.from("回答"))
                .metadata(ChatResponseMetadata.builder()
                        .modelName("gpt-test")
                        .tokenUsage(new TokenUsage(120, 45))
                        .build())
                .build();
        assertDoesNotThrow(() ->
                listener.onResponse(new ChatModelResponseContext(response, request, provider(), attributes)));
    }

    @Test
    void 元数据缺失时静默降级() {
        Map<Object, Object> attributes = new HashMap<>();
        ChatRequest request = request();
        listener.onRequest(new ChatModelRequestContext(request, provider(), attributes));
        ChatResponse response = ChatResponse.builder().aiMessage(AiMessage.from("回答")).build();
        assertDoesNotThrow(() ->
                listener.onResponse(new ChatModelResponseContext(response, request, provider(), attributes)));
    }

    @Test
    void 请求期缺失时直接响应不抛异常() {
        // 真实场景不会出现（attributes 由框架创建并贯穿），防御性覆盖：无起点也能算出 -1 耗时
        ChatRequest request = request();
        ChatResponse response = ChatResponse.builder()
                .aiMessage(AiMessage.from("回答"))
                .metadata(ChatResponseMetadata.builder().tokenUsage(new TokenUsage(1, 1)).build())
                .build();
        assertDoesNotThrow(() ->
                listener.onResponse(new ChatModelResponseContext(response, request, provider(), new HashMap<>())));
    }

    @Test
    void 失败回调不抛异常() {
        assertDoesNotThrow(() ->
                listener.onError(new ChatModelErrorContext(
                        new IllegalStateException("上游超时"), request(), provider(), new HashMap<>())));
    }

    @Test
    void 不可变attributes也不会抛() {
        // 契约核心：监听器自身故障绝不能打断聊天链路，最坏只丢一行日志
        Map<Object, Object> immutable = Map.of();
        assertDoesNotThrow(() ->
                listener.onRequest(new ChatModelRequestContext(request(), provider(), immutable)));
        ChatResponse response = ChatResponse.builder().aiMessage(AiMessage.from("回答")).build();
        assertDoesNotThrow(() ->
                listener.onResponse(new ChatModelResponseContext(response, request(), provider(), immutable)));
    }

    private static ModelProvider provider() {
        return ModelProvider.OTHER;
    }

    private static ChatRequest request() {
        return ChatRequest.builder().messages(List.of(UserMessage.from("你好"))).modelName("gpt-test").build();
    }

    // ==================== 落库链路（PLAN-USAGE-STATS） ====================

    @TempDir
    Path tempDir;

    private LlmUsageStatsStore newStore() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new LlmUsageStatsStore(jdbc);
    }

    private static ChatRequest requestWithEffort(String effort) {
        return ChatRequest.builder()
                .messages(List.of(UserMessage.from("你好")))
                .modelName("gpt-test")
                .parameters(OpenAiChatRequestParameters.builder().reasoningEffort(effort).build())
                .build();
    }

    private Map<String, Object> singleRow(LlmUsageStatsStore store) {
        List<Map<String, Object>> rows = store.llmCalls(0L, 1, 0);
        assertEquals(1, rows.size());
        return rows.get(0);
    }

    @Test
    void 落库_openAI协议_思考开启与缓存思考token() {
        LlmUsageStatsStore store = newStore();
        var listener = new LlmCallLogListener("p1", "openai", "智谱", false, store);
        ChatRequest request = requestWithEffort("high");
        Map<Object, Object> attributes = new HashMap<>();
        listener.onRequest(new ChatModelRequestContext(request, provider(), attributes));
        OpenAiTokenUsage usage = OpenAiTokenUsage.builder()
                .inputTokenCount(1000)
                .outputTokenCount(200)
                .totalTokenCount(1200)
                .inputTokensDetails(OpenAiTokenUsage.InputTokensDetails.builder().cachedTokens(700).build())
                .outputTokensDetails(OpenAiTokenUsage.OutputTokensDetails.builder().reasoningTokens(150).build())
                .build();
        ChatResponse response = ChatResponse.builder()
                .aiMessage(AiMessage.from("回答"))
                .metadata(ChatResponseMetadata.builder().modelName("glm-5").tokenUsage(usage).build())
                .build();
        listener.onResponse(new ChatModelResponseContext(response, request, provider(), attributes));

        Map<String, Object> row = singleRow(store);
        assertEquals("glm-5", row.get("model"));
        assertEquals("智谱", row.get("provider"));
        assertEquals("high", row.get("reasoning_effort"));
        assertEquals(1, row.get("thinking_enabled"));
        assertEquals(1000L, ((Number) row.get("input_tokens")).longValue());
        assertEquals(700L, ((Number) row.get("cached_tokens")).longValue());
        assertEquals(150L, ((Number) row.get("reasoning_tokens")).longValue());
        assertEquals(1, row.get("success"));
        assertTrue(((Number) row.get("duration_ms")).longValue() >= 0);
    }

    @Test
    void 落库_effort_none视为关闭_未设置按档案兜底() {
        LlmUsageStatsStore store = newStore();
        var listener = new LlmCallLogListener("p1", "openai", null, true, store);
        ChatRequest request = requestWithEffort("none");
        Map<Object, Object> attributes = new HashMap<>();
        listener.onRequest(new ChatModelRequestContext(request, provider(), attributes));
        listener.onResponse(new ChatModelResponseContext(
                ChatResponse.builder()
                        .aiMessage(AiMessage.from("ok"))
                        .metadata(ChatResponseMetadata.builder().modelName("m").tokenUsage(new TokenUsage(1, 1)).build())
                        .build(),
                request, provider(), attributes));
        assertEquals(0, singleRow(store).get("thinking_enabled"), "effort=none → 思考关闭");

        // 未设置 effort：档案推理标注 true → 开
        var store2 = newStore();
        var listener2 = new LlmCallLogListener("p1", "anthropic", null, true, store2);
        ChatRequest plain = request();
        Map<Object, Object> attrs2 = new HashMap<>();
        listener2.onRequest(new ChatModelRequestContext(plain, provider(), attrs2));
        listener2.onResponse(new ChatModelResponseContext(
                ChatResponse.builder()
                        .aiMessage(AiMessage.from("ok"))
                        .metadata(ChatResponseMetadata.builder().modelName("claude")
                                .tokenUsage(new AnthropicTokenUsage.Builder()
                                        .inputTokenCount(100)
                                        .outputTokenCount(50)
                                        .cacheCreationInputTokens(30)
                                        .cacheReadInputTokens(20)
                                        .build()).build())
                        .build(),
                plain, provider(), attrs2));
        Map<String, Object> row = singleRow(store2);
        assertEquals(1, row.get("thinking_enabled"), "无 effort + 档案推理模型 → 开");
        assertEquals(20L, ((Number) row.get("cached_tokens")).longValue(), "Anthropic cacheReadInputTokens");
    }

    @Test
    void 落库_失败回调记success零() {
        LlmUsageStatsStore store = newStore();
        var listener = new LlmCallLogListener("p1", "openai", "智谱", false, store);
        ChatRequest request = request();
        Map<Object, Object> attributes = new HashMap<>();
        listener.onRequest(new ChatModelRequestContext(request, provider(), attributes));
        listener.onError(new ChatModelErrorContext(
                new IllegalStateException("上游超时"), request, provider(), attributes));
        Map<String, Object> row = singleRow(store);
        assertEquals(0, row.get("success"));
        assertTrue(((String) row.get("error")).contains("上游超时"));
        assertEquals("智谱", row.get("provider"));
    }

    /** P1-6 归属链路：transformer 线程 setCurrent → onRequest 同线程读走转存 attributes → 落库行带会话/回合。 */
    @Test
    void 落库_归属贯穿_threadLocal塞入经attributes落库() {
        LlmUsageStatsStore store = newStore();
        var listener = new LlmCallLogListener("p1", "openai", "智谱", false, store);
        ChatRequest request = request();
        Map<Object, Object> attributes = new HashMap<>();
        top.dddpeter.himate.llm.LlmCallLogListener.setCurrent("s-attr", "t-attr");
        listener.onRequest(new ChatModelRequestContext(request, provider(), attributes));
        listener.onResponse(new ChatModelResponseContext(
                ChatResponse.builder()
                        .aiMessage(AiMessage.from("ok"))
                        .metadata(ChatResponseMetadata.builder().modelName("glm-5")
                                .tokenUsage(new TokenUsage(1, 1)).build())
                        .build(),
                request, provider(), attributes));
        Map<String, Object> row = singleRow(store);
        assertEquals("s-attr", row.get("session_id"), "会话归属应落库");
        assertEquals("t-attr", row.get("turn_id"), "回合归属应落库");

        // 旁路调用（未 setCurrent / 已被读走）→ 归属 NULL，不炸
        Map<Object, Object> attributes2 = new HashMap<>();
        listener.onRequest(new ChatModelRequestContext(request, provider(), attributes2));
        listener.onError(new ChatModelErrorContext(
                new IllegalStateException("错"), request, provider(), attributes2));
        List<Map<String, Object>> rows = store.llmCalls(0L, 10, 0);
        assertEquals(2, rows.size(), "两行");
        // llmCalls 按 ts DESC, id DESC——后落的失败回调行在前（索引 0），归属为 NULL 不炸
        assertNull(rows.get(0).get("session_id"), "失败回调无会话归属");
        assertNull(rows.get(0).get("turn_id"), "失败回调无回合归属");
    }

    @Test
    void 落库_无store时为纯日志模式() {
        var listener = new LlmCallLogListener("p1", "openai");
        ChatRequest request = request();
        Map<Object, Object> attributes = new HashMap<>();
        assertDoesNotThrow(() -> {
            listener.onRequest(new ChatModelRequestContext(request, provider(), attributes));
            listener.onResponse(new ChatModelResponseContext(
                    ChatResponse.builder().aiMessage(AiMessage.from("ok")).build(),
                    request, provider(), attributes));
        });
    }
}
