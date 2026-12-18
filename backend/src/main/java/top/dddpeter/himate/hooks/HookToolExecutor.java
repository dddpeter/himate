package top.dddpeter.himate.hooks;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;

/**
 * hook 装饰器（PLAN-HOOKS）：包在工具 executor 最外层（用户策略闸先于熔断/统计/观察），
 * PreToolUse 决策拦截、PostToolUse 审计旁路。
 *
 * <p>包装位置：{@code McpFirstToolProvider} 内置与 MCP 工具统一加壳时套最外层——
 * 链路（外→内）变为 HookToolExecutor → LessonObservationRecorder → ToolRepetitionGuard
 * → ToolCallStatsExecutor/McpToolGuard → 真实工具。被 hook 拦截的调用不进入内层：
 * 不计数、不观察、更不执行。
 */
public class HookToolExecutor implements ToolExecutor {

    private final HookService hooks;
    private final ToolExecutor delegate;

    /** 包装入口：hooks 为 null（未装配/测试）时原样返回内层，零开销。 */
    public static ToolExecutor over(HookService hooks, ToolExecutor inner) {
        return hooks == null ? inner : new HookToolExecutor(hooks, inner);
    }

    private HookToolExecutor(HookService hooks, ToolExecutor delegate) {
        this.hooks = hooks;
        this.delegate = delegate;
    }

    @Override
    public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
        String sessionId = sessionIdOf(context == null ? null : context.chatMemoryId());
        String blocked = hooks.preToolUseBlock(sessionId, request.name(), request.arguments(), request.id());
        if (blocked != null) {
            return ToolExecutionResult.builder().isError(true).resultText(blocked).build();
        }
        ToolExecutionResult result = delegate.executeWithContext(request, context);
        hooks.postToolUseAudit(sessionId, request.name(), request.arguments(), request.id(), result.resultText());
        return result;
    }

    @Override
    public String execute(ToolExecutionRequest request, Object memoryId) {
        String sessionId = sessionIdOf(memoryId);
        String blocked = hooks.preToolUseBlock(sessionId, request.name(), request.arguments(), request.id());
        if (blocked != null) {
            // 纯文本通道无 isError 位：文本本身已含拦截语义（denyText 开头【】标记）
            return blocked;
        }
        String result = delegate.execute(request, memoryId);
        hooks.postToolUseAudit(sessionId, request.name(), request.arguments(), request.id(), result);
        return result;
    }

    private static String sessionIdOf(Object memoryId) {
        if (memoryId == null) {
            return null;
        }
        return memoryId instanceof String s ? s : String.valueOf(memoryId);
    }
}
