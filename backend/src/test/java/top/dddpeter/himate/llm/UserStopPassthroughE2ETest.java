package top.dddpeter.himate.llm;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.AiServices;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;
import top.dddpeter.himate.service.UserStoppedException;

/**
 * 端到端验证：工具里抛 UserStoppedException，经真实 langchain4j 工具执行链后能否抵达调用方。
 *
 * <p>这是本次修复的核心假设，不能只靠 handler 单测：{@code ToolService.executeWithErrorHandling}
 * 用 {@code catch (Exception)} 包住工具调用，然后由我们注册的 handler 决定是「返回回执」还是
 * 「重新抛出」。默认 handler 两个分支都返回回执，所以异常永远走不到 agent 循环之外——
 * 这正是「用户已停止本回合」被当普通工具错误、模型还要多组织一跳回复的根因。
 */
class UserStopPassthroughE2ETest {

    interface Assistant {
        String chat(String userMessage);
    }

    static class StopSignalTools {
        @Tool("立刻抛用户停止信号")
        String blowUp(@P("忽略") String ignored) {
            throw new UserStoppedException();
        }

        @Tool("抛普通工具错误")
        String normalError(@P("忽略") String ignored) {
            throw new IllegalStateException("普通工具故障");
        }
    }

    /** 按脚本依次返回：第一次要求调工具，第二次给最终答复。 */
    static class ScriptedChatModel implements ChatModel {
        private final Deque<ChatResponse> script = new ArrayDeque<>();
        private final String toolName;

        ScriptedChatModel(String toolName, int toolRounds) {
            this.toolName = toolName;
            for (int i = 0; i < toolRounds; i++) {
                script.add(ChatResponse.builder()
                        .aiMessage(AiMessage.from(List.of(ToolExecutionRequest.builder()
                                .id("call_" + i).name(toolName).arguments("{\"ignored\":\"x\"}").build())))
                        .build());
            }
            script.add(ChatResponse.builder().aiMessage(AiMessage.from("最终答复")).build());
        }

        @Override
        public ChatResponse doChat(ChatRequest request) {
            ChatResponse next = script.poll();
            return next == null
                    ? ChatResponse.builder().aiMessage(AiMessage.from("最终答复")).build()
                    : next;
        }
    }

    private static Assistant assistant(String toolName, int toolRounds,
                                       dev.langchain4j.service.tool.ToolExecutionErrorHandler handler) {
        var builder = AiServices.builder(Assistant.class)
                .chatModel(new ScriptedChatModel(toolName, toolRounds))
                .tools(new StopSignalTools());
        if (handler != null) {
            builder.toolExecutionErrorHandler(handler);
        }
        return builder.build();
    }

    @Test
    void 默认handler下停止异常被吞成回执_模型还会再跑一跳() {
        // 复现缺陷：不注册 handler 时异常不达调用方，助手正常返回「最终答复」
        // （意思是模型拿到了工具回执、又组织了一次回复——正是要消除的行为）
        Assistant plain = assistant("blowUp", 1, null);

        String reply = plain.chat("干活");

        assertTrue(reply.contains("最终答复"), "默认 handler 会吞掉停止异常并让循环继续: " + reply);
    }

    @Test
    void 注册handler后停止异常穿透AiServices抵达调用方() {
        Assistant guarded = assistant("blowUp", 1, UserStopPropagatingErrorHandler.INSTANCE);

        UserStoppedException thrown = assertThrows(UserStoppedException.class,
                () -> guarded.chat("干活"),
                "停止异常必须上穿 AiServices，交给 onError 的 userStopped 收口分支");
        assertTrue(thrown.getMessage().contains("用户已停止本回合"));
    }

    @Test
    void 注册handler后普通工具错误仍是回执_循环继续() {
        // 不能把所有工具错误都上抛：普通错误要让模型自纠（默认语义），否则一次读文件失败就整轮回滚
        Assistant guarded = assistant("normalError", 1, UserStopPropagatingErrorHandler.INSTANCE);

        String reply = guarded.chat("干活");

        assertFalse(reply.isBlank());
        assertTrue(reply.contains("最终答复"), "普通工具错误应回执给模型并继续循环: " + reply);
    }
}
