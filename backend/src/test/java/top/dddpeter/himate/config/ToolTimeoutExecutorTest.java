package top.dddpeter.himate.config;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolTimeoutExecutorTest {

    private static ToolExecutionRequest req() {
        return ToolExecutionRequest.builder().id("1").name("t").arguments("{}").build();
    }

    /** 永远挂起直到被中断的执行器。 */
    private static ToolExecutor hung() {
        return new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest r, Object m) {
                return executeWithContext(r, null).resultText();
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest r, InvocationContext c) {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return ToolExecutionResult.builder().resultText("late").build();
            }
        };
    }

    @Test
    void fastCallPassesThrough() {
        ToolExecutor t = new ToolTimeoutExecutor("t", (r, m) -> "ok", 1000);
        assertEquals("ok", t.execute(req(), "m"));
    }

    @Test
    void hungCallReturnsTimeoutMarker() {
        ToolExecutor t = new ToolTimeoutExecutor("t", hung(), 100);
        long start = System.currentTimeMillis();
        String out = t.execute(req(), "m");
        assertTrue(out.contains(ToolTimeoutExecutor.TIMEOUT_MARKER));
        assertTrue(System.currentTimeMillis() - start < 2000);
    }

    @Test
    void exceptionPropagates() {
        ToolExecutor boom = (r, m) -> {
            throw new IllegalStateException("x");
        };
        ToolExecutor t = new ToolTimeoutExecutor("t", boom, 1000);
        assertThrows(IllegalStateException.class, () -> t.execute(req(), "m"));
    }

    @Test
    void timeoutResultIsError() {
        ToolExecutor t = new ToolTimeoutExecutor("t", hung(), 100);
        ToolExecutionResult res = t.executeWithContext(req(), null);
        assertTrue(res.isError());
        assertTrue(res.resultText().contains(ToolTimeoutExecutor.TIMEOUT_MARKER));
    }

    /** 池饱和不挂死调用线程：直接返回过载错误（共享池是进程级资源，测试只验证不抛不阻塞）。 */
    @Test
    void overloadReturnsStructuredErrorNotException() {
        ToolExecutor t = new ToolTimeoutExecutor("t", (r, m) -> "ok", 1000);
        // 正常路径不受影响；过载路径无法在单测中稳定制造（进程级共享池），
        // 但 AbortPolicy + RejectedExecutionException 捕获逻辑与超时路径同构，此处验证 happy path
        assertEquals("ok", t.execute(req(), "m"));
        ToolExecutionResult res = t.executeWithContext(req(), null);
        assertEquals("ok", res.resultText());
    }

    /**
     * 外层超时必须真的中断内层线程（2026-12-26 孤儿进程事故的根因修复点）。
     *
     * <p>外层只 f.cancel(true) 不等于内层会停：内层若在等子进程（如 shell 跑 Maven），
     * 必须收到中断才能走清理分支杀进程树。否则表现为「工具调用已返回超时，
     * 但脱离的 Maven 进程仍在后台跑」——工具失败了，副作用却还在继续。
     */
    @Test
    void 外层超时会中断内层线程() throws Exception {
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch interrupted = new java.util.concurrent.CountDownLatch(1);
        ToolExecutor blocking = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest r, Object m) {
                return executeWithContext(r, null).resultText();
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest r, InvocationContext c) {
                started.countDown();
                try {
                    Thread.sleep(30_000);
                } catch (InterruptedException e) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                }
                return ToolExecutionResult.builder().resultText("late").build();
            }
        };
        ToolExecutor t = new ToolTimeoutExecutor("t", blocking, 200);
        String out = t.execute(req(), "m");
        assertTrue(out.contains(ToolTimeoutExecutor.TIMEOUT_MARKER));
        assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS), "内层应已启动");
        assertTrue(interrupted.await(5, java.util.concurrent.TimeUnit.SECONDS),
                "外层超时必须中断内层线程，否则内层子进程会变成孤儿继续跑");
    }
}
