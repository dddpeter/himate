package top.dddpeter.himate.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * 契约测试：钉住「畸形工具参数 → 回执 → 模型自纠 → 循环继续」这条链在真实 langchain4j
 * 工具执行链上成立。
 *
 * <p>为什么不能只靠 handler 单测：handler 是否被调用，取决于框架把异常分到哪个通道
 * （{@code ToolService.executeWithErrorHandling} 按 {@code instanceof ToolArgumentsException} 分流）。
 * langchain4j 升级后若分流口径或 {@code wrapToolArgumentsExceptions} 默认值变了，单测照样绿，
 * 但线上又回到「整回合报废」——必须用真实 DefaultToolExecutor 跑一遍才算数。
 */
class MalformedToolArgumentsContractTest {

    interface Assistant {
        String chat(String userMessage);
    }

    static class EchoTools {
        @Tool("回显文本")
        String echo(@P("要回显的文本") String text) {
            return "echo:" + text;
        }
    }

    /** 第一次吐畸形参数（复现事故形态：字段间缺逗号），之后给最终答复；记录每轮收到的消息。 */
    static class MalformedThenOkModel implements ChatModel {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicReference<List<ChatMessage>> secondRoundMessages = new AtomicReference<>();

        @Override
        public ChatResponse doChat(ChatRequest request) {
            int n = calls.incrementAndGet();
            if (n == 1) {
                return ChatResponse.builder()
                        .aiMessage(AiMessage.from(ToolExecutionRequest.builder()
                                .id("call_bad").name("echo")
                                // 真实事故形态：第二个字段前缺逗号
                                .arguments("{\"text\": \"hello\" \"extra\": 1}").build()))
                        .build();
            }
            secondRoundMessages.set(request.messages());
            return ChatResponse.builder().aiMessage(AiMessage.from("最终答复")).build();
        }
    }

    private static Assistant build(MalformedThenOkModel model,
                                   dev.langchain4j.service.tool.ToolArgumentsErrorHandler argsHandler) {
        var builder = AiServices.builder(Assistant.class)
                .chatModel(model)
                .tools(new EchoTools())
                .toolExecutionErrorHandler(UserStopPropagatingErrorHandler.INSTANCE);
        if (argsHandler != null) {
            builder.toolArgumentsErrorHandler(argsHandler);
        }
        return builder.build();
    }

    @Test
    void 不配参数handler时畸形参数打倒整回合_复现事故() {
        MalformedThenOkModel model = new MalformedThenOkModel();
        Assistant plain = build(model, null);

        // 框架默认 ToolArgumentsErrorHandler 是重抛：异常穿出 AiServices
        RuntimeException thrown = assertThrows(RuntimeException.class, () -> plain.chat("干活"),
                "不配 handler 时畸形参数应打倒整回合（这是修复前的缺陷行为）");
        assertTrue(thrown.getMessage() == null || thrown.getMessage().contains("JsonParseException")
                        || causeChainHas(thrown, "JsonParseException"),
                "应能追溯到 Jackson 解析失败: " + thrown);
        assertEquals(1, model.calls.get(), "模型只被调用一次——没有机会自纠");
    }

    @Test
    void 配置后畸形参数转回执_模型自纠_循环继续() {
        MalformedThenOkModel model = new MalformedThenOkModel();
        Assistant guarded = build(model, ToolArgumentsRecoveryHandler.INSTANCE);

        String reply = guarded.chat("干活");

        assertEquals("最终答复", reply, "循环必须继续到模型给出最终答复");
        assertEquals(2, model.calls.get(), "模型应被再次调用以纠正参数");
        List<ChatMessage> round2 = model.secondRoundMessages.get();
        ToolExecutionResultMessage resultMsg = round2.stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .findFirst()
                .orElseThrow(() -> new AssertionError("第二轮消息里应有工具回执"));
        assertTrue(Boolean.TRUE.equals(resultMsg.isError()), "回执必须是 isError=true");
        assertTrue(resultMsg.text().contains("【工具参数格式错误】"), "回执应是纠正指引: " + resultMsg.text());
        assertTrue(resultMsg.text().contains("echo"), "回执要点名工具");
    }

    @Test
    void 合法参数不受影响() {
        AtomicInteger calls = new AtomicInteger();
        ChatModel okModel = new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                if (calls.incrementAndGet() == 1) {
                    return ChatResponse.builder()
                            .aiMessage(AiMessage.from(ToolExecutionRequest.builder()
                                    .id("call_ok").name("echo").arguments("{\"text\": \"hi\"}").build()))
                            .build();
                }
                return ChatResponse.builder().aiMessage(AiMessage.from("最终答复")).build();
            }
        };
        Assistant guarded = AiServices.builder(Assistant.class)
                .chatModel(okModel)
                .tools(new EchoTools())
                .toolExecutionErrorHandler(UserStopPropagatingErrorHandler.INSTANCE)
                .toolArgumentsErrorHandler(ToolArgumentsRecoveryHandler.INSTANCE)
                .build();

        assertEquals("最终答复", guarded.chat("干活"));
        assertEquals(2, calls.get());
    }

    private static boolean causeChainHas(Throwable t, String simpleName) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c.getClass().getSimpleName().equals(simpleName)) {
                return true;
            }
            if (c.getCause() == c) {
                break;
            }
        }
        return false;
    }
}
