package top.dddpeter.himate.llm;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.listener.ChatModelErrorContext;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.ChatResponseMetadata;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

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
}
