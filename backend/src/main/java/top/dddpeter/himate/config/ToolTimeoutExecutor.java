package top.dddpeter.himate.config;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 工具级超时装饰器（PLAN-SUBAGENT-MVP P1-3，防「单次调用挂死」拖垮整回合）：
 * 把内层执行丢到独立线程，超过 {@code timeoutMs} 即返回带 {@value #TIMEOUT_MARKER} 的
 * 结构化错误文本（不抛异常——让模型换路，与 {@link McpToolGuard} 同口径）。
 *
 * <p>超时后内层线程无法安全强杀，仅中断并放弃等待；线程池为守护线程，不阻塞退出。
 * 包装位置：{@code McpFirstToolProvider} 两条链的最内层（统计/熔断仍能看见超时结果）。
 */
public class ToolTimeoutExecutor implements ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolTimeoutExecutor.class);

    /** 超时结果标记（统计层据此判失败）。 */
    public static final String TIMEOUT_MARKER = "[TOOL_TIMEOUT]";

    private final String toolName;
    private final ToolExecutor delegate;
    private final long timeoutMs;
    private final ExecutorService pool;

    public ToolTimeoutExecutor(String toolName, ToolExecutor delegate, long timeoutMs) {
        this.toolName = toolName;
        this.delegate = delegate;
        this.timeoutMs = timeoutMs <= 0 ? Long.MAX_VALUE : timeoutMs;
        this.pool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "tool-timeout-" + toolName);
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
        Future<ToolExecutionResult> f = pool.submit(() -> delegate.executeWithContext(request, context));
        try {
            return f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            log.warn("工具 [{}] 执行超时（{}ms），已中断", toolName, timeoutMs);
            return ToolExecutionResult.builder()
                    .resultText(TIMEOUT_MARKER + " 工具 " + toolName + " 执行超过 " + timeoutMs
                            + "ms 已中断。请缩小任务范围或换用其他工具，不要原样重试。")
                    .isError(true)
                    .build();
        } catch (Exception e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(cause);
        }
    }

    @Override
    public String execute(ToolExecutionRequest request, Object memoryId) {
        Future<String> f = pool.submit(() -> delegate.execute(request, memoryId));
        try {
            return f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            log.warn("工具 [{}] 执行超时（{}ms），已中断", toolName, timeoutMs);
            return TIMEOUT_MARKER + " 工具 " + toolName + " 执行超过 " + timeoutMs
                    + "ms 已中断。请缩小任务范围或换用其他工具，不要原样重试。";
        } catch (Exception e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(cause);
        }
    }
}
