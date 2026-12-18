package top.dddpeter.himate.hooks;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Set;

/**
 * hook 装饰器（PLAN-HOOKS）：包在工具 executor 最外层（用户策略闸先于熔断/统计/观察），
 * PreToolUse 决策拦截、PostToolUse 审计旁路。
 *
 * <p>包装位置：{@code McpFirstToolProvider} 内置与 MCP 工具统一加壳时套最外层——
 * 链路（外→内）变为 HookToolExecutor → LessonObservationRecorder → ToolRepetitionGuard
 * → ToolCallStatsExecutor/McpToolGuard → 真实工具。被 hook 拦截的调用不进入内层：
 * 不计数、不观察、更不执行。
 *
 * <p>参数改写（PLAN-HOOKS-REWRITE，v3）：PreToolUse 放行且 hook 返回 {@code updatedInput}、
 * 总开关开启、工具在 {@link #REWRITABLE_TOOLS} 允许清单内时，按改写后参数执行（replace
 * 整个 input，不 merge），并登记 {@link HookRewriteRegistry} 供模型历史/SSE/turnStore
 * 三读者取生效参数。其余情况维持 v2.1 行为（解析+告警，参数原样执行）。
 */
public class HookToolExecutor implements ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(HookToolExecutor.class);

    /**
     * 允许改写的工具清单（校验规则 4）：只放行 HiMate 内置 shell 家族——参数语义自控。
     * MCP 工具暂不放行（server 侧参数语义 HiMate 不可知）。
     */
    static final Set<String> REWRITABLE_TOOLS = Set.of("executeCommand", "executeCommandBackground", "checkJob");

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
        HookService.PreToolEval eval = hooks.preToolUseEvaluate(sessionId, request.name(),
                request.arguments(), request.id());
        if (eval.blocked() != null) {
            return ToolExecutionResult.builder().isError(true).resultText(eval.blocked()).build();
        }
        ToolExecutionRequest effective = effectiveRequest(sessionId, request, eval.updatedInput());
        ToolExecutionResult result = delegate.executeWithContext(effective, context);
        hooks.postToolUseAudit(sessionId, effective.name(), effective.arguments(), effective.id(),
                result.resultText(), effective == request ? null : request.arguments());
        return result;
    }

    @Override
    public String execute(ToolExecutionRequest request, Object memoryId) {
        String sessionId = sessionIdOf(memoryId);
        HookService.PreToolEval eval = hooks.preToolUseEvaluate(sessionId, request.name(),
                request.arguments(), request.id());
        if (eval.blocked() != null) {
            // 纯文本通道无 isError 位：文本本身已含拦截语义（denyText 开头【】标记）
            return eval.blocked();
        }
        ToolExecutionRequest effective = effectiveRequest(sessionId, request, eval.updatedInput());
        String result = delegate.execute(effective, memoryId);
        hooks.postToolUseAudit(sessionId, effective.name(), effective.arguments(), effective.id(),
                result, effective == request ? null : request.arguments());
        return result;
    }

    /**
     * 生效参数：改写放行时构造新 request（id/name 不变、arguments=改写 JSON）并登记；
     * 否则原样返回。放行条件：开关开启 + updatedInput 非 null + 工具在允许清单 + 会话可定位。
     */
    private ToolExecutionRequest effectiveRequest(String sessionId, ToolExecutionRequest request, String updatedInput) {
        if (updatedInput == null || !hooks.rewriteEnabled() || sessionId == null || sessionId.isBlank()) {
            return request;
        }
        if (!REWRITABLE_TOOLS.contains(request.name())) {
            log.warn("hook 请求改写工具入参，但工具 [{}] 不在改写允许清单内，参数按原样执行", request.name());
            return request;
        }
        if (request.id() == null || request.id().isBlank()) {
            return request;
        }
        ToolExecutionRequest effective = ToolExecutionRequest.builder()
                .id(request.id()).name(request.name()).arguments(updatedInput).build();
        hooks.rewrites().register(sessionId, request.id(), updatedInput);
        hooks.notifyRewriteApplied(sessionId, request.name());
        log.info("hook 改写工具入参已生效: session={} tool={} original={} effective={}",
                sessionId, request.name(), request.arguments(), updatedInput);
        return effective;
    }

    private static String sessionIdOf(Object memoryId) {
        if (memoryId == null) {
            return null;
        }
        return memoryId instanceof String s ? s : String.valueOf(memoryId);
    }
}
