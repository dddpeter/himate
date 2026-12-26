package top.dddpeter.himate.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonParseException;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.exception.ToolArgumentsException;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.service.tool.ToolErrorContext;
import org.junit.jupiter.api.Test;
import top.dddpeter.himate.service.UserStoppedException;

/**
 * 模型吐畸形 JSON 参数时，必须转成回执让模型自纠，而不是让异常穿透打倒整回合。
 *
 * <p>背景（2026-12-26）：参数错误通道（ToolArgumentsErrorHandler）此前未配置，框架默认
 * 实现是重抛，JsonParseException 一路穿到 HiMateService.onError 被收口成 UPSTREAM_FAIL。
 */
class ToolArgumentsRecoveryHandlerTest {

    private final ToolArgumentsRecoveryHandler handler = ToolArgumentsRecoveryHandler.INSTANCE;

    private static ToolErrorContext ctx(String toolName, Throwable raw) {
        return ToolErrorContext.builder()
                .toolExecutionRequest(ToolExecutionRequest.builder()
                        .id("c1").name(toolName).arguments("{\"a\": 1 \"b\": 2}").build())
                .invocationContext(InvocationContext.builder()
                        .invocationId(java.util.UUID.randomUUID())
                        .interfaceName("HiMateAssistant")
                        .methodName("chat")
                        .methodArguments(java.util.List.of())
                        .chatMemoryId("test-session")
                        .invocationParameters(InvocationParameters.from(java.util.Map.of()))
                        .timestamp(java.time.Instant.now())
                        .build())
                .rawError(new RuntimeException("raw"))
                .build();
    }

    /** 复现真实事故形态：Jackson 报错带多行 Location，被框架包成 ToolArgumentsException。 */
    private static ToolArgumentsException realWorldError() {
        JsonParseException cause = new JsonParseException(null,
                "Unexpected character ('r' (code 114)): was expecting comma to separate Object entries\n"
                        + " at [Source: REDACTED; line: 1, column: 792]");
        return new ToolArgumentsException(cause);
    }

    @Test
    void 畸形参数转成回执而非抛穿() {
        var result = handler.handle(realWorldError(), ctx("writeFile", null));

        String text = result.text();
        assertTrue(text.contains("writeFile"), "回执要点名工具");
        assertTrue(text.contains("column: 792") || text.contains("Unexpected character"),
                "回执要带 Jackson 原始报错供模型定位");
        assertTrue(text.contains("不要原样重发"), "回执要给出纠正指引");
        assertFalse(text.contains("[Source: REDACTED"), "多行 Location 的源提示不进回执");
    }

    @Test
    void 回执不含参数原文() {
        var result = handler.handle(realWorldError(), ctx("writeFile", null));
        assertFalse(result.text().contains("{\"a\": 1"), "参数原文是坏 JSON，对模型无帮助且不该回显");
    }

    @Test
    void 工具名缺失时不崩() {
        var result = handler.handle(new ToolArgumentsException("boom"), null);
        assertTrue(result.text().contains("【工具参数格式错误】"));
    }

    @Test
    void 根因消息为空时用类名() {
        var result = handler.handle(new ToolArgumentsException(new RuntimeException()), ctx("grep", null));
        assertTrue(result.text().contains("RuntimeException"));
    }

    @Test
    void 用户停止信号必须穿透() {
        UserStoppedException stop = new UserStoppedException();
        ToolArgumentsException wrapped = new ToolArgumentsException(stop);

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> handler.handle(wrapped, ctx("executeCommand", null)));
        assertTrue(UserStopPropagatingErrorHandler.isUserStop(thrown), "停止信号不能被吞成回执");
    }

    @Test
    void 裸停止异常原样上抛() {
        UserStoppedException stop = new UserStoppedException();
        assertSame(stop, assertThrows(UserStoppedException.class,
                () -> handler.handle(stop, ctx("readFile", null))));
    }
}
