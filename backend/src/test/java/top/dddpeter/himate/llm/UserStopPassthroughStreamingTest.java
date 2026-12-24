package top.dddpeter.himate.llm;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.TokenStream;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import top.dddpeter.himate.service.UserStoppedException;

/**
 * 流式链路（真实生产路径）验证：工具抛 UserStoppedException 后，{@link TokenStream}
 * 的 {@code onError} 能否收到它。
 *
 * <p>为什么必须单独测：主对话走 {@code StreamingAssistant.chat(...)} 返回 TokenStream，
 * 工具轮次在流式回调里执行，异常传播路径与同步 {@code ChatModel} 完全不同（同步那套由
 * UserStopPassthroughE2ETest 覆盖）。若流式路径下异常被吞成工具回执，本修复在生产上等于没生效。
 */
class UserStopPassthroughStreamingTest {

    interface StreamAssistant {
        TokenStream chat(String userMessage);
    }

    static class StopTools {
        @Tool("立刻抛用户停止信号")
        String blowUp(@P("忽略") String ignored) {
            throw new UserStoppedException();
        }
    }

    /** 第一次要求调工具，第二次给最终答复。 */
    static class ScriptedStreamingModel implements StreamingChatModel {
        private final Deque<ChatResponse> script = new ArrayDeque<>();

        ScriptedStreamingModel(String toolName) {
            script.add(ChatResponse.builder()
                    .aiMessage(AiMessage.from(List.of(ToolExecutionRequest.builder()
                            .id("call_0").name(toolName).arguments("{\"ignored\":\"x\"}").build())))
                    .build());
            script.add(ChatResponse.builder().aiMessage(AiMessage.from("最终答复")).build());
        }

        @Override
        public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
            ChatResponse next = script.poll();
            ChatResponse resp = next == null
                    ? ChatResponse.builder().aiMessage(AiMessage.from("最终答复")).build()
                    : next;
            handler.onCompleteResponse(resp);
        }
    }

    private static StreamAssistant assistant(dev.langchain4j.service.tool.ToolExecutionErrorHandler handler) {
        var builder = AiServices.builder(StreamAssistant.class)
                .streamingChatModel(new ScriptedStreamingModel("blowUp"))
                .tools(new StopTools());
        if (handler != null) {
            builder.toolExecutionErrorHandler(handler);
        }
        return builder.build();
    }

    /** 跑完整个 TokenStream：返回 {start 同步抛的异常, onError 收到的异常}。 */
    private static Throwable[] runAndCaptureError(StreamAssistant assistant) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> onError = new AtomicReference<>();
        Throwable thrownByStart = null;
        try {
            assistant.chat("干活")
                    .onPartialResponse(t -> { })
                    .onCompleteResponse(r -> done.countDown())
                    .onError(e -> {
                        onError.set(e);
                        done.countDown();
                    })
                    .start();
        } catch (Throwable t) {
            // 工具轮次里抛的异常直接穿透 start 栈（不走 onError 回调）
            thrownByStart = t;
            done.countDown();
        }
        assertTrue(done.await(20, TimeUnit.SECONDS), "TokenStream 未在 20 秒内结束");
        return new Throwable[] {thrownByStart, onError.get()};
    }

    @Test
    void 流式链路下注册handler后停止异常从start同步抛穿() throws Exception {
        Throwable[] r = runAndCaptureError(assistant(UserStopPropagatingErrorHandler.INSTANCE));

        // 关键事实（2026-12-24 实测）：流式工具轮次的异常走 start() 同步抛出，onError 收不到。
        // 所以 HiMateService 的 start() catch 必须自己识别 userStopped，不能只依赖 onError 分支。
        assertTrue(r[0] != null, "停止异常应从 start() 抛出，实际 start 未抛、onError=" + r[1]);
        assertTrue(UserStopPropagatingErrorHandler.isUserStop(r[0]),
                "start() 抛出的应是停止类异常，实际: " + r[0]);
    }

    @Test
    void 流式链路下默认handler吞掉停止异常() throws Exception {
        // 复现缺陷：不注册 handler 时异常被当工具回执吞掉，start 与 onError 都拿不到停止信号
        Throwable[] r = runAndCaptureError(assistant(null));

        boolean startSawStop = r[0] != null && UserStopPropagatingErrorHandler.isUserStop(r[0]);
        boolean onErrorSawStop = r[1] != null && UserStopPropagatingErrorHandler.isUserStop(r[1]);
        assertTrue(!startSawStop && !onErrorSawStop,
                "默认 handler 下不应出现停止信号（这正是缺陷），实际 start=" + r[0] + " onError=" + r[1]);
    }
}
