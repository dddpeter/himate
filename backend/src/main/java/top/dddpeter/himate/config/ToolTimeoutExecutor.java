package top.dddpeter.himate.config;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 工具级超时装饰器（PLAN-SUBAGENT-MVP P1-3，防「单次调用挂死」拖垮整回合）：
 * 把内层执行丢到独立线程，超过 {@code timeoutMs} 即返回带 {@value #TIMEOUT_MARKER} 的
 * 结构化错误文本（不抛异常——让模型换路，与 {@link McpToolGuard} 同口径）。
 *
 * <p>超时后内层线程无法安全强杀，仅中断并放弃等待；线程池为守护线程，不阻塞退出。
 * 包装位置：{@code McpFirstToolProvider} 两条链的最内层（统计/熔断仍能看见超时结果）。
 *
 * <p><b>共享池</b>：工具实例随 assistant 缓存重建而反复创建，若每工具各建一个单线程池，
 * 线程数会随工具数（含动态 MCP 工具）无上限膨胀且旧池线程永不复用。故全进程共用一个
 * 有界池：队列满时直接返回「繁忙」错误而非无限排队——排队等待同样会拖住回合。
 */
public class ToolTimeoutExecutor implements ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolTimeoutExecutor.class);

    /** 超时结果标记（统计层据此判失败）。 */
    public static final String TIMEOUT_MARKER = "[TOOL_TIMEOUT]";

    /** 池饱和标记（工具并发超限，模型可稍后重试）。 */
    public static final String OVERLOAD_MARKER = "[TOOL_OVERLOAD]";

    /** 共享池线程数：工具调用多为 IO 阻塞，按 CPU 数放大但设上限。 */
    private static final int POOL_SIZE = Math.min(32, Math.max(8, Runtime.getRuntime().availableProcessors() * 2));

    /** 等待队列上限：超出即判定过载，不无限堆积。 */
    private static final int QUEUE_CAPACITY = 256;

    private static final ExecutorService SHARED_POOL = newPool();

    private final String toolName;
    private final ToolExecutor delegate;
    private final long timeoutMs;

    public ToolTimeoutExecutor(String toolName, ToolExecutor delegate, long timeoutMs) {
        this.toolName = toolName;
        this.delegate = delegate;
        this.timeoutMs = timeoutMs <= 0 ? Long.MAX_VALUE : timeoutMs;
    }

    /** 全进程共享的有界池：守护线程、有界队列、满即拒绝（不阻塞调用线程）。 */
    private static ExecutorService newPool() {
        ThreadFactory factory = new ThreadFactory() {
            private final AtomicInteger seq = new AtomicInteger();

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "tool-timeout-" + seq.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        };
        ThreadPoolExecutor pool = new ThreadPoolExecutor(POOL_SIZE, POOL_SIZE, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY), factory, new ThreadPoolExecutor.AbortPolicy());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    /** 过载错误文本：池满时给模型明确的换路指引（不等、不挂死）。 */
    private String overloadResult() {
        return OVERLOAD_MARKER + " 工具 " + toolName + " 并发已满，请稍后重试或换用其他工具。";
    }

    @Override
    public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
        Future<ToolExecutionResult> f;
        try {
            f = SHARED_POOL.submit(() -> delegate.executeWithContext(request, context));
        } catch (RejectedExecutionException e) {
            log.warn("工具 [{}] 并发池已满，返回过载错误", toolName);
            return ToolExecutionResult.builder().resultText(overloadResult()).isError(true).build();
        }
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
        Future<String> f;
        try {
            f = SHARED_POOL.submit(() -> delegate.execute(request, memoryId));
        } catch (RejectedExecutionException e) {
            log.warn("工具 [{}] 并发池已满，返回过载错误", toolName);
            return overloadResult();
        }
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
