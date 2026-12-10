package top.dddpeter.himate.config;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.dddpeter.himate.db.LlmUsageStatsStore;

/**
 * 工具调用统计装饰器：包在真实 {@link ToolExecutor} 外层，每次执行落一行
 * {@code tool_call_stats}（时间点、会话、工具名、MCP server、耗时、成败、错误摘要）。
 *
 * <p>包装位置（PLAN-USAGE-STATS）：MCP 工具在 {@code McpManager} 按 server 分组构建时
 * 作为最内层包装（server 名只有那里知道）；内置工具在 {@code McpFirstToolProvider}
 * 组装时包装（mcpServer=null）。统计看到的是真实执行（失败守卫改写之前），口径：
 * <ul>
 *   <li>{@code isError=true} 或异常抛出 → 失败；</li>
 *   <li>结果文本含 {@link McpToolGuard#TIMEOUT_MARKER}（MCP 超时，框架层 isError=false）→ 失败；</li>
 *   <li>其余 → 成功。</li>
 * </ul>
 *
 * <p><b>容错哲学</b>：统计是旁路观测——落库失败只 warn 不影响工具执行；异常原样透传，
 * 不改变任何执行语义。
 */
public class ToolCallStatsExecutor implements ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolCallStatsExecutor.class);

    private final String toolName;
    /** MCP server 名；null = 内置工具。 */
    private final String mcpServer;
    private final ToolExecutor delegate;
    /** 可为 null（测试/统计关闭时不落库）。 */
    private final LlmUsageStatsStore store;

    public ToolCallStatsExecutor(String toolName, String mcpServer, ToolExecutor delegate,
                                 LlmUsageStatsStore store) {
        this.toolName = toolName;
        this.mcpServer = mcpServer;
        this.delegate = delegate;
        this.store = store;
    }

    @Override
    public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
        long start = System.nanoTime();
        try {
            ToolExecutionResult result = delegate.executeWithContext(request, context);
            record(context, start, isSuccess(result), result.resultText());
            return result;
        } catch (Exception e) {
            record(context, start, false, e.toString());
            throw e;
        }
    }

    @Override
    public String execute(ToolExecutionRequest request, Object memoryId) {
        long start = System.nanoTime();
        try {
            String result = delegate.execute(request, memoryId);
            record(memoryId, start, isSuccessText(result), result);
            return result;
        } catch (Exception e) {
            record(memoryId, start, false, e.toString());
            throw e;
        }
    }

    private boolean isSuccess(ToolExecutionResult result) {
        if (result.isError()) {
            return false;
        }
        return isSuccessText(result.resultText());
    }

    /** 文本级失败判定：MCP 超时走 isError=false 的普通文本（见 McpToolGuard 类注）。 */
    private static boolean isSuccessText(String resultText) {
        return resultText == null || !resultText.contains(McpToolGuard.TIMEOUT_MARKER);
    }

    private void record(InvocationContext context, long startNanos, boolean success, String detail) {
        record(memoryIdOf(context), startNanos, success, detail);
    }

    private void record(Object memoryId, long startNanos, boolean success, String detail) {
        if (store == null) {
            return;
        }
        try {
            store.recordToolCall(sessionIdOf(memoryId), toolName, mcpServer,
                    (System.nanoTime() - startNanos) / 1_000_000L, success, detail);
        } catch (Exception e) {
            log.warn("工具统计落库失败（不影响执行）: tool={} error={}", toolName, e.getMessage());
        }
    }

    private static String memoryIdOf(InvocationContext context) {
        if (context == null || context.chatMemoryId() == null) {
            return null;
        }
        Object id = context.chatMemoryId();
        return id instanceof String s ? s : String.valueOf(id);
    }

    private static String sessionIdOf(Object memoryId) {
        if (memoryId == null) {
            return null;
        }
        return memoryId instanceof String s ? s : String.valueOf(memoryId);
    }
}
