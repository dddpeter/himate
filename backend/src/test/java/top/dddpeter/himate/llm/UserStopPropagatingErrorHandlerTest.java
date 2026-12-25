package top.dddpeter.himate.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.service.tool.ToolErrorContext;
import org.junit.jupiter.api.Test;
import top.dddpeter.himate.service.UserStoppedException;

/**
 * 用户停止必须穿透 langchain4j 默认 toolExecutionErrorHandler。
 *
 * <p>背景（2026-12-24 实测）：默认 handler 把任何工具异常——包括 StopCheck 抛出的
 * UserStoppedException——warn 一条后转成工具回执塞回给模型（日志原文
 * "The error message is being returned to the LLM"）。后果是停止后 agent 循环不终止、
 * 模型还要对着「用户已停止本回合」再组织一跳回复，而 HiMateService.onError 的
 * userStopped 收口分支（回合标 INTERRUPTED、立即放锁）永远等不到信号。
 */
class UserStopPropagatingErrorHandlerTest {

    private final UserStopPropagatingErrorHandler handler = UserStopPropagatingErrorHandler.INSTANCE;

    private static ToolErrorContext ctx(String toolName) {
        return ToolErrorContext.builder()
                .toolExecutionRequest(ToolExecutionRequest.builder()
                        .id("c1").name(toolName).arguments("{}").build())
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

    @Test
    void 用户停止异常原样上抛而非变成工具回执() {
        UserStoppedException stop = new UserStoppedException();

        UserStoppedException thrown = assertThrows(UserStoppedException.class,
                () -> handler.handle(stop, ctx("executeCommand")));
        assertSame(stop, thrown, "应原样抛出同一个异常实例");
    }

    @Test
    void 包装在cause链里的停止异常也能穿透() {
        // langchain4j 传的是 rawError 的 cause；ToolTimeoutExecutor 的 Future.get 包装是常态
        RuntimeException wrapped = new RuntimeException("wrapped",
                new IllegalStateException(new UserStoppedException()));

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> handler.handle(wrapped, ctx("grep")));
        assertSame(wrapped, thrown);
    }

    @Test
    void 非RuntimeException的停止异常兜底转成UserStoppedException() {
        // 按类名后缀匹配（跨类加载器/版本漂移时 instanceOf 会失效）：命中但又不是
        // RuntimeException 的话，必须兜底转成标准异常，不能漏成普通回执
        FakeUserStoppedException checked = new FakeUserStoppedException();

        UserStoppedException thrown = assertThrows(UserStoppedException.class,
                () -> handler.handle(checked, ctx("gitStatus")));
        assertEquals("用户已停止本回合", thrown.getMessage());
    }

    /** 类名以 UserStoppedException 结尾、但不是 RuntimeException 的仿冒异常（复现类加载器漂移）。 */
    static class FakeUserStoppedException extends Exception {
        FakeUserStoppedException() {
            super("仿冒停止信号");
        }
    }

    @Test
    void 普通工具错误保持默认语义即回执给模型() {
        RuntimeException boom = new RuntimeException("磁盘满了");

        var result = handler.handle(boom, ctx("writeFile"));

        assertFalse(result.text().isBlank());
        assertEquals("磁盘满了", result.text());
    }

    @Test
    void 重复调用熔断Error原样上抛而非变成工具回执() {
        ToolLoopAbortedError abort = new ToolLoopAbortedError("executeCommand", 12);

        ToolLoopAbortedError thrown = assertThrows(ToolLoopAbortedError.class,
                () -> handler.handle(abort, ctx("executeCommand")));
        assertSame(abort, thrown, "应原样抛出同一个 Error 实例");
    }

    @Test
    void 并发执行下被RuntimeException包装的熔断Error仍能穿透() {
        // executeToolsConcurrently 路径：CompletableFuture.get → ExecutionException →
        // ToolService 把非 RuntimeException 的 cause 包成 RuntimeException(cause=Error)。
        // 不还原成 Error 抛出就会被当成普通工具错误喂回模型，熔断硬终止失效。
        ToolLoopAbortedError abort = new ToolLoopAbortedError("writeFile", 9);
        RuntimeException wrapped = new RuntimeException("wrapped", abort);

        ToolLoopAbortedError thrown = assertThrows(ToolLoopAbortedError.class,
                () -> handler.handle(wrapped, ctx("writeFile")));
        assertSame(abort, thrown, "应抛出 cause 链里的原始熔断 Error，而非包装后的 RuntimeException");
    }

    @Test
    void 普通错误消息为空时给稳定回执() {
        var result = handler.handle(new RuntimeException(), ctx("readFile"));

        assertEquals("工具执行失败", result.text());
    }

    @Test
    void 判定口径与HiMateService一致_类名后缀与cause链() {
        assertTrue(UserStopPropagatingErrorHandler.isUserStop(new UserStoppedException()));
        assertTrue(UserStopPropagatingErrorHandler.isUserStop(
                new RuntimeException(new UserStoppedException())));
        assertFalse(UserStopPropagatingErrorHandler.isUserStop(new RuntimeException("普通错误")));
        assertFalse(UserStopPropagatingErrorHandler.isUserStop(
                new IllegalStateException("用户已停止本回合")));
    }

    @Test
    void 自引用cause链不死循环() {
        RuntimeException selfRef = new RuntimeException("循环") {
            @Override
            public synchronized Throwable getCause() {
                return this;
            }
        };

        assertFalse(UserStopPropagatingErrorHandler.isUserStop(selfRef));
        assertInstanceOf(String.class, handler.handle(selfRef, ctx("listDir")).text());
    }
}
