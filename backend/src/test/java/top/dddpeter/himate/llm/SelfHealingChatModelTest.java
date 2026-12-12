package top.dddpeter.himate.llm;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SelfHealingChatModel 行为测试：净化透传、1214 参数类错误自动重试、两连败降级最小序列、
 * 非参数类错误不重试直接抛出。
 */
class SelfHealingChatModelTest {

    private static final String BODY_1214 =
            "{\"error\":{\"code\":\"1214\",\"message\":\"messages 参数非法。请检查文档。\"}}";

    /** 脚本化 fake：按预设逐次返回响应或抛异常，并记录每次收到的请求。 */
    static class ScriptedChatModel implements ChatModel {
        final List<ChatRequest> requests = new ArrayList<>();
        final Deque<Object> script = new ArrayDeque<>(); // ChatResponse 或 RuntimeException

        @Override
        public ChatResponse chat(ChatRequest request) {
            requests.add(request);
            Object next = script.poll();
            if (next instanceof RuntimeException e) {
                throw e;
            }
            return next != null ? (ChatResponse) next
                    : ChatResponse.builder().aiMessage(AiMessage.from("ok")).build();
        }
    }

    private static ChatRequest dirtyRequest() {
        // 故意带缺 id 的工具配对：装饰器应先净化再委托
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
    void sanitizesMessagesBeforeDelegate() {
        ScriptedChatModel delegate = new ScriptedChatModel();
        SelfHealingChatModel model = new SelfHealingChatModel(delegate);

        model.chat(dirtyRequest());

        assertEquals(1, delegate.requests.size());
        ChatMessage ai = delegate.requests.get(0).messages().get(2);
        assertNotNull(((AiMessage) ai).toolExecutionRequests().get(0).id(), "委托请求里的 tool_call id 应已补齐");
    }

    @Test
    void retriesOnceOn1214ThenSucceeds() {
        ScriptedChatModel delegate = new ScriptedChatModel();
        delegate.script.add(new RuntimeException(BODY_1214));
        SelfHealingChatModel model = new SelfHealingChatModel(delegate);

        ChatResponse resp = model.chat(dirtyRequest());

        assertEquals("ok", resp.aiMessage().text());
        assertEquals(2, delegate.requests.size(), "首败后应原样重试一次");
        assertEquals(delegate.requests.get(0).messages(), delegate.requests.get(1).messages());
    }

    @Test
    void fallsBackToMinimalSequenceAfterTwoFailures() {
        ScriptedChatModel delegate = new ScriptedChatModel();
        delegate.script.add(new RuntimeException(BODY_1214));
        delegate.script.add(new RuntimeException(BODY_1214));
        SelfHealingChatModel model = new SelfHealingChatModel(delegate);

        ChatResponse resp = model.chat(dirtyRequest());

        assertEquals("ok", resp.aiMessage().text());
        assertEquals(3, delegate.requests.size());
        ChatRequest minimal = delegate.requests.get(2);
        assertEquals(2, minimal.messages().size(), "降级序列应为 system + 最后一条 user");
        assertEquals(SystemMessage.class, minimal.messages().get(0).getClass());
        assertEquals(UserMessage.from("谢谢"), minimal.messages().get(1));
    }

    @Test
    void nonParamErrorPropagatesWithoutRetry() {
        ScriptedChatModel delegate = new ScriptedChatModel();
        delegate.script.add(new RateLimitException("{\"error\":{\"code\":\"1113\",\"message\":\"余额不足\"}}"));
        SelfHealingChatModel model = new SelfHealingChatModel(delegate);

        assertThrows(RateLimitException.class, () -> model.chat(dirtyRequest()));
        assertEquals(1, delegate.requests.size(), "非参数类错误不得重试");
    }

    @Test
    void finalFailureAfterExhaustedRetriesThrowsLastError() {
        ScriptedChatModel delegate = new ScriptedChatModel();
        delegate.script.add(new RuntimeException(BODY_1214));
        delegate.script.add(new RuntimeException(BODY_1214));
        delegate.script.add(new RuntimeException(BODY_1214));
        SelfHealingChatModel model = new SelfHealingChatModel(delegate);

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> model.chat(dirtyRequest()));
        assertTrue(thrown.getMessage().contains("1214"));
        assertEquals(3, delegate.requests.size());
    }

    // ---- 瞬态故障退避重试（超时/断连/5xx）----

    @Test
    void transientErrorRetriesUntilSuccess() {
        ScriptedChatModel delegate = new ScriptedChatModel();
        // 前 2 次瞬态失败（503），第 3 次成功——验证有限重试后收敛
        delegate.script.add(new RuntimeException("HTTP 503 Service Unavailable"));
        delegate.script.add(new RuntimeException("HTTP 503 Service Unavailable"));
        SelfHealingChatModel model = new SelfHealingChatModel(delegate);

        ChatResponse resp = model.chat(dirtyRequest());

        assertEquals("ok", resp.aiMessage().text());
        assertEquals(3, delegate.requests.size(), "2 次瞬态失败后第 3 次成功");
    }

    @Test
    void transientErrorExhaustsRetriesThenThrows() {
        ScriptedChatModel delegate = new ScriptedChatModel();
        // 持续瞬态失败——耗尽 MAX_TRANSIENT_RETRIES(2) 次重试后抛出
        delegate.script.add(new RuntimeException("HTTP 503 Service Unavailable"));
        delegate.script.add(new RuntimeException("HTTP 503 Service Unavailable"));
        delegate.script.add(new RuntimeException("HTTP 503 Service Unavailable"));
        SelfHealingChatModel model = new SelfHealingChatModel(delegate);

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> model.chat(dirtyRequest()));
        assertTrue(thrown.getMessage().contains("503"));
        assertEquals(3, delegate.requests.size(), "1 次首发 + 2 次瞬态重试 = 3 次调用");
    }
}
