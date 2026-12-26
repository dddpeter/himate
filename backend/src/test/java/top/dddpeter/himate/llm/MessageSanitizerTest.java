package top.dddpeter.himate.llm;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.exception.RateLimitException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MessageSanitizer 行为测试：null id 配对、孤儿结果丢弃、未回应 tool_calls 补合成结果、
 * 空白文本兜底、幂等性、参数类错误识别、最小序列降级。
 */
class MessageSanitizerTest {

    private static ToolExecutionRequest req(String id, String name, String args) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments(args).build();
    }

    // ---- null id 补齐与配对 ----

    @Test
    void fillsNullIdsOnRequestAndResultPair() {
        List<ChatMessage> in = List.of(
                UserMessage.from("查天气"),
                AiMessage.builder().text("").toolExecutionRequests(List.of(req(null, "weather", "{}"))).build(),
                ToolExecutionResultMessage.from(null, "weather", "晴 25℃"));
        MessageSanitizer.Result result = MessageSanitizer.sanitize(in);

        assertTrue(result.changed());
        assertEquals(3, result.messages().size());
        AiMessage ai = (AiMessage) result.messages().get(1);
        ToolExecutionResultMessage tr = (ToolExecutionResultMessage) result.messages().get(2);
        assertNotNull(ai.toolExecutionRequests().get(0).id());
        assertEquals(ai.toolExecutionRequests().get(0).id(), tr.id());
        assertTrue(result.fixes().containsKey(MessageSanitizer.FixType.FILLED_NULL_REQUEST_ID));
        assertTrue(result.fixes().containsKey(MessageSanitizer.FixType.FILLED_NULL_RESULT_ID));
    }

    @Test
    void nullIdResultsPairInOrder() {
        List<ChatMessage> in = List.of(
                UserMessage.from("查两地"),
                AiMessage.builder().text("").toolExecutionRequests(List.of(
                        req(null, "weather", "{\"city\":\"a\"}"), req(null, "weather", "{\"city\":\"b\"}"))).build(),
                ToolExecutionResultMessage.from(null, "weather", "晴"),
                ToolExecutionResultMessage.from(null, "weather", "雨"));
        MessageSanitizer.Result result = MessageSanitizer.sanitize(in);

        AiMessage ai = (AiMessage) result.messages().get(1);
        String id0 = ai.toolExecutionRequests().get(0).id();
        String id1 = ai.toolExecutionRequests().get(1).id();
        assertNotEquals(id0, id1);
        assertEquals(id0, ((ToolExecutionResultMessage) result.messages().get(2)).id());
        assertEquals(id1, ((ToolExecutionResultMessage) result.messages().get(3)).id());
    }

    // ---- 孤儿结果与未回应请求 ----

    @Test
    void dropsOrphanResult() {
        List<ChatMessage> in = List.of(
                UserMessage.from("你好"),
                ToolExecutionResultMessage.from("call_x", "weather", "晴"));
        MessageSanitizer.Result result = MessageSanitizer.sanitize(in);

        assertEquals(1, result.messages().size());
        assertInstanceOf(UserMessage.class, result.messages().get(0));
        assertTrue(result.fixes().containsKey(MessageSanitizer.FixType.DROPPED_ORPHAN_RESULT));
    }

    @Test
    void synthesizesInterruptedResultForUnansweredToolCalls() {
        // 工具链中途失败残留：assistant 带 tool_calls 但没有结果 → 补"被中断"结果
        List<ChatMessage> in = List.of(
                UserMessage.from("查天气"),
                AiMessage.builder().text("").toolExecutionRequests(List.of(req("call_1", "weather", "{}"))).build(),
                UserMessage.from("换个城市再查"));
        MessageSanitizer.Result result = MessageSanitizer.sanitize(in);

        assertEquals(4, result.messages().size());
        ToolExecutionResultMessage synthesized = (ToolExecutionResultMessage) result.messages().get(2);
        assertEquals("call_1", synthesized.id());
        assertEquals("weather", synthesized.toolName());
        assertEquals(MessageSanitizer.INTERRUPTED_RESULT_TEXT, synthesized.text());
        assertTrue(result.fixes().containsKey(MessageSanitizer.FixType.SYNTHESIZED_INTERRUPTED_RESULT));
    }

    @Test
    void trailingUnansweredToolCallsGetSyntheticResult() {
        List<ChatMessage> in = List.of(
                UserMessage.from("查天气"),
                AiMessage.builder().text("").toolExecutionRequests(List.of(req("call_1", "weather", "{}"))).build());
        MessageSanitizer.Result result = MessageSanitizer.sanitize(in);

        assertEquals(3, result.messages().size());
        assertEquals(MessageSanitizer.INTERRUPTED_RESULT_TEXT,
                ((ToolExecutionResultMessage) result.messages().get(2)).text());
    }

    // ---- 空白内容兜底 ----

    @Test
    void dropsEmptyAssistantMessage() {
        List<ChatMessage> in = List.of(UserMessage.from("你好"), AiMessage.from(""));
        MessageSanitizer.Result result = MessageSanitizer.sanitize(in);

        assertEquals(1, result.messages().size());
        assertTrue(result.fixes().containsKey(MessageSanitizer.FixType.DROPPED_EMPTY_MESSAGE));
    }

    @Test
    void replacesBlankToolResultText() {
        List<ChatMessage> in = List.of(
                UserMessage.from("查"),
                AiMessage.builder().text("").toolExecutionRequests(List.of(req("call_1", "weather", "{}"))).build(),
                ToolExecutionResultMessage.from("call_1", "weather", " "));
        MessageSanitizer.Result result = MessageSanitizer.sanitize(in);

        assertEquals(MessageSanitizer.EMPTY_TOOL_RESULT_TEXT,
                ((ToolExecutionResultMessage) result.messages().get(2)).text());
        assertTrue(result.fixes().containsKey(MessageSanitizer.FixType.REPLACED_BLANK_TEXT));
    }

    @Test
    void replacesBlankUserMessageText() {
        List<ChatMessage> in = List.of(UserMessage.from("   "));
        MessageSanitizer.Result result = MessageSanitizer.sanitize(in);

        assertEquals(1, result.messages().size());
        assertEquals(MessageSanitizer.EMPTY_USER_TEXT, ((UserMessage) result.messages().get(0)).singleText());
        assertTrue(result.fixes().containsKey(MessageSanitizer.FixType.REPLACED_BLANK_TEXT));
    }

    // ---- 幂等与无操作 ----

    @Test
    void cleanSequenceUntouched() {
        List<ChatMessage> in = List.of(
                SystemMessage.from("你是助手"),
                UserMessage.from("你好"),
                AiMessage.from("你好！"),
                UserMessage.from("查天气"),
                AiMessage.builder().text("").toolExecutionRequests(List.of(req("call_1", "weather", "{}"))).build(),
                ToolExecutionResultMessage.from("call_1", "weather", "晴"),
                AiMessage.from("今天晴。"));
        MessageSanitizer.Result result = MessageSanitizer.sanitize(in);

        assertFalse(result.changed());
        assertEquals(in.size(), result.messages().size());
    }

    @Test
    void sanitizeIsIdempotent() {
        List<ChatMessage> in = List.of(
                UserMessage.from("查天气"),
                AiMessage.builder().text("").toolExecutionRequests(List.of(req(null, "weather", "{}"))).build(),
                ToolExecutionResultMessage.from(null, "weather", "晴"),
                UserMessage.from("谢谢"));
        MessageSanitizer.Result first = MessageSanitizer.sanitize(in);
        MessageSanitizer.Result second = MessageSanitizer.sanitize(first.messages());

        assertFalse(second.changed());
        assertEquals(first.messages(), second.messages());
    }

    // ---- 参数类错误识别 ----

    @Test
    void recognizesZhipu1214Body() {
        RuntimeException e = new RuntimeException("{\"error\":{\"code\":\"1214\",\"message\":\"messages 参数非法。请检查文档。\"}}");
        assertTrue(MessageSanitizer.isMessageParamError(e));
        // 嵌在 cause 链里也能识别
        assertTrue(MessageSanitizer.isMessageParamError(new RuntimeException("wrap", e)));
    }

    @Test
    void rejectsNonParamErrors() {
        assertFalse(MessageSanitizer.isMessageParamError(
                new RateLimitException("{\"error\":{\"code\":\"1113\",\"message\":\"余额不足\"}}")));
        assertFalse(MessageSanitizer.isMessageParamError(new RuntimeException("connection reset")));
        assertFalse(MessageSanitizer.isMessageParamError(new RuntimeException()));
    }

    @Test
    void recognizesInvalidRequestAboutMessages() {
        InvalidRequestException e = new InvalidRequestException(
                "400: messages must contain the tool call id referenced by the tool result");
        assertTrue(MessageSanitizer.isMessageParamError(e));
    }

    // ---- 上下文超限识别（overflow 恢复） ----

    @Test
    void recognizesOpenAiContextOverflowBody() {
        RuntimeException e = new RuntimeException("{\"error\":{\"message\":\"This model's maximum context length"
                + " is 8192 tokens. However, your messages resulted in 10000 tokens. Please reduce the length"
                + " of the messages.\",\"code\":\"context_length_exceeded\"}}");
        assertTrue(MessageSanitizer.isContextOverflow(e));
        // 嵌在 cause 链里（SelfHealing 包装）也能识别
        assertTrue(MessageSanitizer.isContextOverflow(new RuntimeException("wrap", e)));
    }

    @Test
    void recognizesAnthropicPromptTooLong() {
        assertTrue(MessageSanitizer.isContextOverflow(
                new RuntimeException("prompt is too long: 210000 tokens > 200000 maximum")));
        assertTrue(MessageSanitizer.isContextOverflow(new RuntimeException("上下文长度超过上限，请缩短输入")));
    }

    @Test
    void recognizesAgnesLongerThanModelContextLength() {
        // 2026-12-12 飞书事故原文：agnes-3.0-flash 网关的超限措辞（不在旧词表里，曾被当普通失败）
        RuntimeException e = new RuntimeException("ContextWindowExceededError: OpenAIException - "
                + "{\"object\":\"error\",\"message\":\"The input (1671747 tokens) is longer than the "
                + "model's context length (524288 tokens).\",\"type\":\"BadRequestError\",\"code\":400}");
        assertTrue(MessageSanitizer.isContextOverflow(e));
        // 弯撇号变体同样识别
        assertTrue(MessageSanitizer.isContextOverflow(new RuntimeException(
                "The input (900000 tokens) is longer than the model\u2019s context length (524288 tokens).")));
    }

    @Test
    void upstreamRequestRejectedIsNotContextOverflow() {
        // 2026-12-12 agnes 上游自身拒绝（trace_id 形态）：provider 侧故障，与上下文水位无关。
        // 严禁误判为超限——否则会误触强制压缩 + 自动续跑链路（用户裁定：不计入对话上下文）
        RuntimeException e = new RuntimeException("{\"error\":{\"code\":\"upstream_request_rejected\","
                + "\"message\":\"Bad Request\",\"trace_id\":\"be6d1331bb61816492824c830f1c0c79\","
                + "\"type\":\"invalid_request_error\"},\"request_id\":\"req_45870c22-ec02\"}");
        assertFalse(MessageSanitizer.isContextOverflow(e));
    }

    @Test
    void recognizesAgnesEstimatedInputGate() {
        // 2026-12-12 实测：agnes 上游 256K 估算门的措辞（param.context_length=262144）——
        // 真超限，必须进 overflow 恢复链路（此前漏判为普通失败）
        RuntimeException e = new RuntimeException("{\"error\":{\"message\":\"estimated input tokens "
                + "exceed the model's context limit\",\"type\":\"invalid_request_error\","
                + "\"param\":{\"context_length\":262144,\"context_limit_rejection\":\"estimated_input\"}}}");
        assertTrue(MessageSanitizer.isContextOverflow(e));
    }

    @Test
    void overflowClassifierDoesNotSwallowOtherErrors() {
        assertFalse(MessageSanitizer.isContextOverflow(
                new RuntimeException("{\"error\":{\"code\":\"1214\",\"message\":\"messages 参数非法。\"}}")));
        assertFalse(MessageSanitizer.isContextOverflow(new RuntimeException("connection reset")));
        assertFalse(MessageSanitizer.isContextOverflow(new RuntimeException()));
        // 反过来：参数类错误不应被当成超限，两个分类互不吞并
        assertFalse(MessageSanitizer.isMessageParamError(
                new RuntimeException("maximum context length exceeded (context_length_exceeded)")));
    }

    // ---- 工具轮数预算耗尽分类 ----

    @Test
    void recognizesRoundTripExhaustedExactMessage() {
        // langchain4j 1.18 ToolService 的原文（循环顶部抛出）
        RuntimeException e = new RuntimeException(
                "Something is wrong, exceeded 12 tool calling round trips (maxToolCallingRoundTrips)");
        assertTrue(MessageSanitizer.isRoundTripExhausted(e));
        // 嵌在 cause 链里（SelfHealingChatModel 包装）也能识别
        assertTrue(MessageSanitizer.isRoundTripExhausted(new RuntimeException("wrap", e)));
    }

    @Test
    void rejectsNonRoundTripErrors() {
        assertFalse(MessageSanitizer.isRoundTripExhausted(
                new RuntimeException("connection reset")));
        assertFalse(MessageSanitizer.isRoundTripExhausted(
                new RuntimeException("{\"error\":{\"code\":\"1214\",\"message\":\"messages 参数非法\"}}")));
        assertFalse(MessageSanitizer.isRoundTripExhausted(new RuntimeException()));
    }

    // ---- 最小序列降级 ----

    @Test
    void minimalSequenceKeepsSystemAndLastUserTurn() {
        List<ChatMessage> in = List.of(
                SystemMessage.from("你是助手"),
                UserMessage.from("第一问"),
                AiMessage.from("第一答"),
                UserMessage.from("查天气"),
                AiMessage.builder().text("").toolExecutionRequests(List.of(req("call_1", "weather", "{}"))).build(),
                ToolExecutionResultMessage.from("call_1", "weather", "晴"));
        List<ChatMessage> minimal = MessageSanitizer.minimalSequence(in);

        assertEquals(SystemMessage.class, minimal.get(0).getClass());
        assertEquals(UserMessage.from("查天气"), minimal.get(1));
        assertEquals(4, minimal.size());
    }

    @Test
    void minimalSequenceWithoutUserSynthesizesUser() {
        List<ChatMessage> in = List.of(SystemMessage.from("s"), AiMessage.from("只剩这条"));
        List<ChatMessage> minimal = MessageSanitizer.minimalSequence(in);

        assertEquals(3, minimal.size());
        assertEquals(AiMessage.from("只剩这条"), minimal.get(1));
        assertEquals(UserMessage.class, minimal.get(2).getClass());
    }

    // ---- GLM 1214 防线：无 user 序列兜底 ----

    @Test
    void sanitizePreservesExistingUserWithoutSynthesis() {
        List<ChatMessage> in = List.of(
                SystemMessage.from("你是助手"),
                UserMessage.from("查天气"),
                AiMessage.builder().text("").toolExecutionRequests(List.of(req("call_1", "weather", "{}"))).build(),
                ToolExecutionResultMessage.from("call_1", "weather", "晴"));
        MessageSanitizer.Result result = MessageSanitizer.sanitize(in);

        assertFalse(result.fixes().containsKey(MessageSanitizer.FixType.SYNTHESIZED_USER_MESSAGE));
        assertEquals(UserMessage.from("查天气"), result.messages().get(1));
    }

    @Test
    void sanitizeWithoutAnyUserSynthesizesPlaceholder() {
        List<ChatMessage> in = List.of(SystemMessage.from("s"), AiMessage.from("答"));
        MessageSanitizer.Result result = MessageSanitizer.sanitize(in);

        assertTrue(result.fixes().containsKey(MessageSanitizer.FixType.SYNTHESIZED_USER_MESSAGE));
        assertEquals(UserMessage.class, result.messages().get(result.messages().size() - 1).getClass());
    }

    @Test
    void sanitizeWithUserIsUnchangedByUserGate() {
        List<ChatMessage> in = List.of(SystemMessage.from("s"), UserMessage.from("在吗"));
        MessageSanitizer.Result result = MessageSanitizer.sanitize(in);

        assertFalse(result.changed());
        assertEquals(2, result.messages().size());
    }

    // ---- 瞬态故障判定（isTransientError）----

    @Test
    void transientErrorDetectsTimeoutExceptions() {
        assertTrue(MessageSanitizer.isTransientError(new java.net.SocketTimeoutException("read timed out")));
        assertTrue(MessageSanitizer.isTransientError(new java.net.ConnectException("Connection refused")));
        assertTrue(MessageSanitizer.isTransientError(new java.io.EOFException("EOF")));
        assertTrue(MessageSanitizer.isTransientError(new java.nio.channels.ClosedChannelException()));
    }

    @Test
    void transientErrorDetectsHttp5xx429Messages() {
        assertTrue(MessageSanitizer.isTransientError(new RuntimeException("HTTP 503 Service Unavailable")));
        assertTrue(MessageSanitizer.isTransientError(new RuntimeException("http 502")));
        assertTrue(MessageSanitizer.isTransientError(new RuntimeException("http 429")));
        assertTrue(MessageSanitizer.isTransientError(new RuntimeException("{\"code\":429}")));
        assertTrue(MessageSanitizer.isTransientError(new RuntimeException("request timed out after 30s")));
        assertTrue(MessageSanitizer.isTransientError(new RuntimeException("connection reset by peer")));
    }

    @Test
    void transientErrorWalksCauseChain() {
        java.net.SocketTimeoutException inner = new java.net.SocketTimeoutException("timed out");
        RuntimeException wrapper = new RuntimeException("stream failed", inner);
        assertTrue(MessageSanitizer.isTransientError(wrapper));
    }

    /** 读空闲看门狗掐断的挂死流是故障不是用户意图：必须走瞬态分流（有产出则自动续跑），不走 INTERRUPTED 收口。 */
    @Test
    void transientErrorDetectsStreamIdleTimeout() {
        assertTrue(MessageSanitizer.isTransientError(new StreamIdleTimeoutException(90_000L)),
                "挂死掐断必须判瞬态，否则自动续跑不触发");
        assertTrue(MessageSanitizer.isTransientError(
                new RuntimeException("wrapped", new StreamIdleTimeoutException(90_000L))), "嵌套在 cause 链里也要认");
    }

    @Test
    void transientErrorRejectsNonTransient() {
        assertFalse(MessageSanitizer.isTransientError(new RuntimeException("余额不足")));
        assertFalse(MessageSanitizer.isTransientError(new RuntimeException("messages 参数非法")));
        assertFalse(MessageSanitizer.isTransientError(new RuntimeException("context_length_exceeded")));
        assertFalse(MessageSanitizer.isTransientError(null));
        assertFalse(MessageSanitizer.isTransientError(new RuntimeException("something else")));
    }
}
