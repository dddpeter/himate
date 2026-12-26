package top.dddpeter.himate.llm;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SelfHealingStreamingChatModel 行为测试：1214 自动重试、已输出后不重试、
 * 非参数类错误直传、净化透传、终态事件不重复。
 */
class SelfHealingStreamingChatModelTest {

    private static final String BODY_1214 =
            "{\"error\":{\"code\":\"1214\",\"message\":\"messages 参数非法。请检查文档。\"}}";

    /** 脚本化 fake 流式模型：chat 时执行 behavior（闭包拿到装饰器传入的 handler）。 */
    static class ScriptedStreamingModel implements StreamingChatModel {
        final List<ChatRequest> requests = new ArrayList<>();
        Consumer<StreamingChatResponseHandler> behavior = h -> h.onCompleteResponse(
                ChatResponse.builder().aiMessage(AiMessage.from("ok")).build());

        @Override
        public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
            requests.add(request);
            behavior.accept(handler);
        }
    }

    /** 记录型外层 handler。 */
    static class RecordingHandler implements StreamingChatResponseHandler {
        final List<String> tokens = new ArrayList<>();
        final List<CompleteToolCall> completedCalls = new ArrayList<>();
        ChatResponse completed;
        Throwable error;
        int errorCount;

        @Override
        public void onPartialResponse(String token) {
            tokens.add(token);
        }

        @Override
        public void onCompleteToolCall(CompleteToolCall complete) {
            completedCalls.add(complete);
        }

        @Override
        public void onCompleteResponse(ChatResponse response) {
            this.completed = response;
        }

        @Override
        public void onError(Throwable t) {
            error = t;
            errorCount++;
        }
    }

    private static ChatRequest dirtyRequest() {
        List<ChatMessage> messages = List.of(
                SystemMessage.from("s"),
                UserMessage.from("查天气"),
                AiMessage.builder().text("").toolExecutionRequests(List.of(
                        ToolExecutionRequest.builder().id(null).name("weather").arguments("{}").build())).build(),
                ToolExecutionResultMessage.from(null, "weather", "晴"),
                UserMessage.from("谢谢"));
        return ChatRequest.builder().messages(messages).build();
    }

    @Test
    void retriesOn1214BeforeAnyOutput() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        SelfHealingStreamingChatModel model = new SelfHealingStreamingChatModel(delegate);

        delegate.behavior = h -> {
            if (delegate.requests.size() == 1) {
                h.onError(new RuntimeException(BODY_1214));
            } else {
                h.onPartialResponse("好");
                h.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("好")).build());
            }
        };

        model.chat(dirtyRequest(), outer);

        assertNull(outer.error);
        assertEquals(0, outer.errorCount);
        assertEquals(List.of("好"), outer.tokens);
        assertEquals("好", outer.completed.aiMessage().text());
        assertEquals(2, delegate.requests.size(), "首败后应原样重试一次");
    }

    @Test
    void noRetryAfterTokensForwarded() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        SelfHealingStreamingChatModel model = new SelfHealingStreamingChatModel(delegate);

        delegate.behavior = h -> {
            h.onPartialResponse("半截");
            h.onError(new RuntimeException(BODY_1214));
        };

        model.chat(dirtyRequest(), outer);

        assertEquals(1, delegate.requests.size(), "已向下游输出过内容后不得重试（避免重复渲染）");
        assertNotNull(outer.error);
        assertEquals(1, outer.errorCount);
    }

    @Test
    void nonParamErrorForwardedDirectly() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        SelfHealingStreamingChatModel model = new SelfHealingStreamingChatModel(delegate);

        delegate.behavior = h -> h.onError(new RateLimitException("余额不足"));

        model.chat(dirtyRequest(), outer);

        assertEquals(1, delegate.requests.size());
        assertNotNull(outer.error);
    }

    @Test
    void transientErrorRetriesUntilSuccess() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        SelfHealingStreamingChatModel model = new SelfHealingStreamingChatModel(delegate);

        // 前 2 次瞬态失败（5xx），第 3 次成功——验证有限重试后收敛
        delegate.behavior = h -> {
            if (delegate.requests.size() <= 2) {
                h.onError(new RuntimeException("HTTP 503 Service Unavailable"));
            } else {
                h.onPartialResponse("稳了");
                h.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("稳了")).build());
            }
        };

        model.chat(dirtyRequest(), outer);

        assertEquals(3, delegate.requests.size(), "2 次瞬态失败后第 3 次成功");
        assertEquals(List.of("稳了"), outer.tokens);
        assertEquals("稳了", outer.completed.aiMessage().text());
        assertNull(outer.error);
    }

    /** 免真睡的装饰器：只记录退避时长（退避序列的边界另有纯函数单测钉住）。 */
    private static SelfHealingStreamingChatModel noSleepModel(StreamingChatModel delegate, List<Long> slept) {
        return new SelfHealingStreamingChatModel(delegate) {
            @Override
            protected void sleepBackoff(long backoffMs) {
                slept.add(backoffMs);
            }
        };
    }

    @Test
    void transientErrorExhaustsRetriesThenForwards() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        List<Long> slept = new ArrayList<>();
        SelfHealingStreamingChatModel model = noSleepModel(delegate, slept);

        // 持续瞬态失败——耗尽 4 次瞬态重试后透传给外层收尾（退避 0.5/1/2/4 秒，合计约 7.5 秒）
        delegate.behavior = h -> h.onError(new RuntimeException("HTTP 503 Service Unavailable"));

        model.chat(dirtyRequest(), outer);

        assertEquals(5, delegate.requests.size(), "1 次首发 + 4 次瞬态重试 = 5 次调用");
        assertNotNull(outer.error, "重试耗尽后应透传给外层");
        assertTrue(outer.error.getMessage().contains("503"));
        long[] expected = {500L, 1_000L, 2_000L, 4_000L};
        assertEquals(expected.length, slept.size());
        for (int i = 0; i < expected.length; i++) {
            long actual = slept.get(i);
            assertTrue(actual >= Math.round(expected[i] * 0.9) && actual <= Math.round(expected[i] * 1.1),
                    "第 " + (i + 1) + " 次退避应在 " + expected[i] + "ms 上下各一成内，实际 " + actual);
        }
    }

    @Test
    void 瞬态重试向会话监听推事件() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        LlmStreamCancellation cancellation = new LlmStreamCancellation();
        LlmTransientRetry retry = new LlmTransientRetry(null);
        List<String> events = new ArrayList<>();
        retry.setListener("s1", (attempt, attemptsMax, backoffMs, code) ->
                events.add(attempt + "/" + attemptsMax + "/" + code));
        List<Long> slept = new ArrayList<>();
        SelfHealingStreamingChatModel model = new SelfHealingStreamingChatModel(delegate, cancellation, retry) {
            @Override
            protected void sleepBackoff(long backoffMs) {
                slept.add(backoffMs);
            }
        };
        // chat 入口与 transformer 同线程：归属已置位、尚未被 HttpClient 入口消费
        cancellation.armCurrent("s1");
        delegate.behavior = h -> h.onError(new RuntimeException("HTTP 429 Too Many Requests"));
        try {
            model.chat(dirtyRequest(), outer);
        } finally {
            cancellation.consumeArmed(); // fake 模型不走 HTTP，手动清掉线程归属防串到别的用例
        }

        assertEquals(List.of("1/4/RATE_LIMIT", "2/4/RATE_LIMIT", "3/4/RATE_LIMIT", "4/4/RATE_LIMIT"), events);
        assertEquals(4, slept.size(), "每推一次事件后等一次退避");
        assertEquals(5, delegate.requests.size());
        assertNotNull(outer.error);
    }

    @Test
    void 重试次数配成零即不重试() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        top.dddpeter.himate.config.AgentTuningSettings tuning =
                org.mockito.Mockito.mock(top.dddpeter.himate.config.AgentTuningSettings.class);
        org.mockito.Mockito.when(tuning.llmTransientRetries()).thenReturn(0);
        SelfHealingStreamingChatModel model =
                new SelfHealingStreamingChatModel(delegate, null, new LlmTransientRetry(tuning));
        delegate.behavior = h -> h.onError(new RuntimeException("HTTP 503 Service Unavailable"));

        model.chat(dirtyRequest(), outer);

        assertEquals(1, delegate.requests.size(), "设为 0 = 不在步骤内重试，直接交外层收尾");
        assertNotNull(outer.error);
    }

    @Test
    void transientErrorNoRetryAfterOutputForwarded() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        SelfHealingStreamingChatModel model = new SelfHealingStreamingChatModel(delegate);

        // 已输出内容后遇瞬态故障——不得重试（避免下游重复渲染）
        delegate.behavior = h -> {
            h.onPartialResponse("半截");
            h.onError(new RuntimeException("connection reset"));
        };

        model.chat(dirtyRequest(), outer);

        assertEquals(1, delegate.requests.size(), "已输出内容后瞬态故障不得重试");
        assertNotNull(outer.error);
        assertEquals(1, outer.errorCount);
    }

    @Test
    void fallsBackToMinimalSequenceAfterTwoFailures() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        SelfHealingStreamingChatModel model = new SelfHealingStreamingChatModel(delegate);

        delegate.behavior = h -> {
            int n = delegate.requests.size();
            if (n <= 2) {
                h.onError(new RuntimeException(BODY_1214));
            } else {
                h.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("降级成功")).build());
            }
        };

        model.chat(dirtyRequest(), outer);

        assertEquals(3, delegate.requests.size());
        assertEquals(2, delegate.requests.get(2).messages().size(), "第三次应为最小序列（system + 最后一条 user）");
        assertEquals("降级成功", outer.completed.aiMessage().text());
        assertNull(outer.error);
    }

    @Test
    void sanitizesMessagesBeforeDelegate() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();

        new SelfHealingStreamingChatModel(delegate).chat(dirtyRequest(), outer);

        ChatMessage ai = delegate.requests.get(0).messages().get(2);
        assertNotNull(((AiMessage) ai).toolExecutionRequests().get(0).id(), "委托请求里的 tool_call id 应已补齐");
        assertEquals("ok", outer.completed.aiMessage().text());
    }

    @Test
    void completeResponseOnlyForwardedOncePerAttempt() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        SelfHealingStreamingChatModel model = new SelfHealingStreamingChatModel(delegate);

        // 迟到的重复 onCompleteResponse / onError 不应穿透造成下游双终态
        delegate.behavior = h -> {
            h.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("一次")).build());
            h.onError(new RuntimeException("迟到回调"));
        };

        model.chat(dirtyRequest(), outer);

        assertNotNull(outer.completed);
        assertEquals("一次", outer.completed.aiMessage().text());
        assertEquals(0, outer.tokens.size());
        // 已决后的迟到错误回调直接透传兜底，不再触发重试逻辑
        assertEquals(1, delegate.requests.size());
    }

    // ==================== 工具调用出站守卫（借鉴 pi：LENGTH 判废 + 参数垫片） ====================

    @Test
    void 截断响应携带工具调用时整批判废不执行() {
        ScriptedStreamingModel scripted = new ScriptedStreamingModel();
        scripted.behavior = h -> {
            h.onPartialResponse("正在写入");
            h.onCompleteToolCall(new CompleteToolCall(0, ToolExecutionRequest.builder()
                    .id("t1").name("writeFile")
                    .arguments("{\"path\": \"a.md\", \"content\": \"被截").build()));
            h.onCompleteResponse(ChatResponse.builder()
                    .aiMessage(AiMessage.builder().text("正在写入").toolExecutionRequests(List.of(
                            ToolExecutionRequest.builder().id("t1").name("writeFile")
                                    .arguments("{\"path\": \"a.md\", \"content\": \"被截").build())).build())
                    .finishReason(FinishReason.LENGTH)
                    .build());
        };
        RecordingHandler out = new RecordingHandler();
        new SelfHealingStreamingChatModel(scripted).chat(
                ChatRequest.builder().messages(UserMessage.from("写文件")).build(), out);

        assertTrue(out.completedCalls.isEmpty(), "判废后不得转发任何工具调用（不执行、无工具事件）: " + out.completedCalls);
        assertNotNull(out.completed);
        assertTrue(out.completed.aiMessage().toolExecutionRequests().isEmpty(), "响应剥离工具调用");
        assertEquals("正在写入", out.completed.aiMessage().text(), "截断文本保留");
        assertNull(out.error);
    }

    @Test
    void 正常工具调用转发且参数被归一() {
        ScriptedStreamingModel scripted = new ScriptedStreamingModel();
        String fenced = "```json" + System.lineSeparator() + "{\"path\": \"a.md\"}" + System.lineSeparator() + "```";
        scripted.behavior = h -> {
            h.onCompleteToolCall(new CompleteToolCall(0, ToolExecutionRequest.builder()
                    .id("t1").name("writeFile").arguments(fenced).build()));
            h.onCompleteResponse(ChatResponse.builder()
                    .aiMessage(AiMessage.builder().text("").toolExecutionRequests(List.of(
                            ToolExecutionRequest.builder().id("t1").name("writeFile").arguments(fenced).build())).build())
                    .finishReason(FinishReason.TOOL_EXECUTION)
                    .build());
        };
        RecordingHandler out = new RecordingHandler();
        new SelfHealingStreamingChatModel(scripted).chat(
                ChatRequest.builder().messages(UserMessage.from("写文件")).build(), out);

        assertEquals(1, out.completedCalls.size(), "正常流工具调用必须转发");
        assertEquals("{\"path\": \"a.md\"}", out.completedCalls.get(0).toolExecutionRequest().arguments(),
                "执行请求参数必须已归一");
        assertEquals("{\"path\": \"a.md\"}", out.completed.aiMessage().toolExecutionRequests().get(0).arguments(),
                "记忆落库的参数与执行请求一致");
        assertNull(out.error);
    }

    // ==================== 空响应重试（turns 静默终止修复） ====================

    @Test
    void 空响应在零产出时原样重试并成功() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        SelfHealingStreamingChatModel model = new SelfHealingStreamingChatModel(delegate);

        // 第 1 次返回空响应（无正文无工具调用），第 2 次正常返回
        delegate.behavior = h -> {
            if (delegate.requests.size() == 1) {
                h.onCompleteResponse(ChatResponse.builder()
                        .aiMessage(AiMessage.builder().text("").build()).build());
            } else {
                h.onPartialResponse("补上了");
                h.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("补上了")).build());
            }
        };

        model.chat(dirtyRequest(), outer);

        assertAll(
                () -> assertEquals(2, delegate.requests.size(), "空响应应原样重试一次"),
                () -> assertNull(outer.error, "重试成功后不得有错误透传"),
                () -> assertEquals(List.of("补上了"), outer.tokens),
                () -> assertEquals("补上了", outer.completed.aiMessage().text()));
    }

    @Test
    void 空响应耗尽重试后透传不再死循环() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        SelfHealingStreamingChatModel model = new SelfHealingStreamingChatModel(delegate);

        // 持续返回空响应——耗尽 MAX_EMPTY_RETRIES(2) 次重试后照常透传，下游按旧行为收尾
        delegate.behavior = h -> h.onCompleteResponse(ChatResponse.builder()
                .aiMessage(AiMessage.builder().text("").build()).build());

        model.chat(dirtyRequest(), outer);

        assertAll(
                () -> assertEquals(3, delegate.requests.size(), "1 次首发 + 2 次空响应重试 = 3 次调用"),
                () -> assertNotNull(outer.completed, "耗尽后空响应照常透传"),
                () -> assertTrue(outer.completed.aiMessage().text().isBlank()),
                () -> assertNull(outer.error));
    }

    @Test
    void 已吐增量后到达的空响应不重试() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        SelfHealingStreamingChatModel model = new SelfHealingStreamingChatModel(delegate);

        // 已向下游吐过正文再收到空响应：下游已渲染半截，重试会导致重复渲染，照常透传
        delegate.behavior = h -> {
            h.onPartialResponse("半截");
            h.onCompleteResponse(ChatResponse.builder()
                    .aiMessage(AiMessage.builder().text("").build()).build());
        };

        model.chat(dirtyRequest(), outer);

        assertEquals(1, delegate.requests.size(), "已输出内容后空响应不得重试");
        assertNotNull(outer.completed);
        assertTrue(outer.completed.aiMessage().text().isBlank());
    }

    @Test
    void 思考后有正文或工具调用的响应不算空() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        SelfHealingStreamingChatModel model = new SelfHealingStreamingChatModel(delegate);

        // 响应带 thinking 无正文但带工具调用：属于有效轮次，必须照常透传不得误判重试
        delegate.behavior = h -> {
            h.onCompleteToolCall(new CompleteToolCall(0, ToolExecutionRequest.builder()
                    .id("t1").name("readFile").arguments("{}").build()));
            h.onCompleteResponse(ChatResponse.builder()
                    .aiMessage(AiMessage.builder().text("").toolExecutionRequests(List.of(
                            ToolExecutionRequest.builder().id("t1").name("readFile").arguments("{}").build()))
                            .build())
                    .build());
        };

        model.chat(dirtyRequest(), outer);

        assertAll(
                () -> assertEquals(1, delegate.requests.size(), "工具调用轮次不得重试"),
                () -> assertEquals(1, outer.completedCalls.size()));
    }

    @Test
    void 内容拦截导致的空响应不重试() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        SelfHealingStreamingChatModel model = new SelfHealingStreamingChatModel(delegate);

        // CONTENT_FILTER 是确定性拦截，重试必然同样失败——直接透传，白烧 token 无意义
        delegate.behavior = h -> h.onCompleteResponse(ChatResponse.builder()
                .aiMessage(AiMessage.builder().text("").build())
                .finishReason(FinishReason.CONTENT_FILTER)
                .build());

        model.chat(dirtyRequest(), outer);

        assertEquals(1, delegate.requests.size(), "内容拦截不得重试");
        assertNotNull(outer.completed);
        assertNull(outer.error);
    }

    @Test
    void 已缓冲工具调用的轮次不判空重试() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        SelfHealingStreamingChatModel model = new SelfHealingStreamingChatModel(delegate);

        // 收到完整工具调用但最终 aiMessage 未带 toolExecutionRequests：
        // 不是空轮，重试会导致 pendingCompleteCalls.clear() 丢弃该轮工具调用
        delegate.behavior = h -> {
            h.onCompleteToolCall(new CompleteToolCall(0, ToolExecutionRequest.builder()
                    .id("t1").name("readFile").arguments("{}").build()));
            h.onCompleteResponse(ChatResponse.builder()
                    .aiMessage(AiMessage.builder().text("").build()).build());
        };

        model.chat(dirtyRequest(), outer);

        assertAll(
                () -> assertEquals(1, delegate.requests.size(), "已缓冲工具调用的轮次不得重试"),
                () -> assertEquals(1, outer.completedCalls.size(), "已缓冲的工具调用不得被丢弃"));
    }

    @Test
    void 已转发思考增量后空响应不重试() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        SelfHealingStreamingChatModel model = new SelfHealingStreamingChatModel(delegate);

        // 已转发 thinking 增量：重试会让思考重复渲染，故不重试（已知限制，换取不重复渲染）
        delegate.behavior = h -> {
            h.onPartialThinking(new dev.langchain4j.model.chat.response.PartialThinking("想一想"));
            h.onCompleteResponse(ChatResponse.builder()
                    .aiMessage(AiMessage.builder().text("").build()).build());
        };

        model.chat(dirtyRequest(), outer);

        assertEquals(1, delegate.requests.size(), "已转发增量后不得重试");
        assertNotNull(outer.completed);
    }

    @Test
    void 重试前丢弃回调线程陈旧会话归属() {
        ScriptedStreamingModel delegate = new ScriptedStreamingModel();
        RecordingHandler outer = new RecordingHandler();
        LlmStreamCancellation cancellation = new LlmStreamCancellation();
        SelfHealingStreamingChatModel model = new SelfHealingStreamingChatModel(delegate, cancellation);

        // 模拟池化线程上的陈旧归属：早前回合 arm 后未及消费（请求构建中途抛异常的泄漏态）
        cancellation.armCurrent("stale-sess");

        delegate.behavior = h -> {
            if (delegate.requests.size() == 1) {
                h.onError(new RuntimeException(BODY_1214));
            } else {
                h.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("好")).build());
            }
        };
        model.chat(dirtyRequest(), outer);

        assertAll(
                () -> assertNull(outer.error, "1214 应自愈重试成功"),
                () -> assertEquals(2, delegate.requests.size(), "重试发生"),
                () -> assertNull(cancellation.consumeArmed(), "重试前必须消费掉陈旧归属——"
                        + "残留值会被后续无关调用的 wrap() 消费，把流登记到错误会话名下（cancelStream 杀错流）"));
    }
}
