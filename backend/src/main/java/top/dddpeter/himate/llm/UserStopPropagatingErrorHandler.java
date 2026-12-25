package top.dddpeter.himate.llm;

import dev.langchain4j.service.tool.ToolErrorContext;
import dev.langchain4j.service.tool.ToolErrorHandlerResult;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.dddpeter.himate.service.UserStoppedException;

/**
 * 工具执行异常处理：普通错误沿用 langchain4j 默认语义（转成工具回执让模型自行纠正），
 * 但「用户停止」必须穿透——默认 handler 会把它当普通错误吞成工具结果回给模型，
 * agent 循环于是多跑一跳（模型对着「用户已停止本回合」还要再组织一次回复），
 * 而 {@code HiMateService.onError} 的 userStopped 收口分支（回合标 INTERRUPTED、
 * 立即放锁、不做 autoResume）永远收不到信号。
 *
 * <p>判类口径与 {@code HiMateService.isUserStopped} 一致：类名后缀匹配 + cause 链遍历。
 * langchain4j 传进来的是 {@code ToolErrorContext.rawError()} 的 cause（见
 * {@code ToolService.executeWithErrorHandling}），而 {@code StopCheck} 抛出的就是裸异常，
 * 两条路径都要能认出来。
 *
 * <p>穿透方式只能是「从 handler 里抛出」：{@link ToolErrorHandlerResult} 只有文本，
 * 没有「终止循环」的表达能力。抛出后经 {@code ToolService.bindToolExecutor} 的包装上翻成
 * {@code onError}，与改动前「未被 handler 捕获」的路径完全一致——本类只把默认 handler
 * 误吞的那一类异常还原回它原本的语义。
 */
public final class UserStopPropagatingErrorHandler implements ToolExecutionErrorHandler {

    private static final Logger log = LoggerFactory.getLogger(UserStopPropagatingErrorHandler.class);

    /** 共享实例（无状态，可跨 assistant 复用）。 */
    public static final UserStopPropagatingErrorHandler INSTANCE = new UserStopPropagatingErrorHandler();

    private UserStopPropagatingErrorHandler() {
    }

    @Override
    public ToolErrorHandlerResult handle(Throwable error, ToolErrorContext context) {
        if (isUserStop(error)) {
            // 不记 error 级日志：用户主动停止不是故障。栈仍留 debug 供排查「谁先置的停止位」
            log.debug("工具执行中用户停止，异常上穿终止 agent 循环: tool={} sessionId={}",
                    context == null || context.toolExecutionRequest() == null
                            ? null : context.toolExecutionRequest().name(),
                    context == null ? null : context.memoryId(),
                    error);
            if (error instanceof RuntimeException re) {
                throw re;
            }
            throw new UserStoppedException();
        }
        // 重复调用熔断（{@link ToolLoopAbortedError}，Error 子类）必须同样穿透：
        // 主链路并发执行工具（executeToolsConcurrently）时，工具在线程池里跑，Error 被
        // CompletableFuture 包成 RuntimeException(cause=Error) 才到本 handler——若不还原成
        // Error 抛出，就会落进下面的「回执给模型自纠」分支，熔断硬终止退化成一句错误文本，
        // 模型继续原样重发烧轮数（2026-12-09 事故防线失效）。
        Error loopAbort = loopAbortError(error);
        if (loopAbort != null) {
            log.warn("工具重复调用熔断上穿终止 agent 循环: tool={} sessionId={} cause={}",
                    context == null || context.toolExecutionRequest() == null
                            ? null : context.toolExecutionRequest().name(),
                    context == null ? null : context.memoryId(),
                    loopAbort.getMessage());
            throw loopAbort;
        }
        // 非停止类错误：保留默认行为（回执给模型自纠），日志口径同默认 handler（warn）
        String text = error == null ? "工具执行失败" : error.getMessage();
        log.warn("工具 [{}] 执行失败，错误信息回给模型: {}",
                context == null || context.toolExecutionRequest() == null
                        ? null : context.toolExecutionRequest().name(), text);
        return ToolErrorHandlerResult.text(text == null || text.isBlank() ? "工具执行失败" : text);
    }

    /** 类名后缀 + cause 链判定（与 HiMateService.isUserStopped 同口径，防自引用成环）。 */
    public static boolean isUserStop(Throwable err) {
        for (Throwable t = err; t != null; t = t.getCause()) {
            if (t instanceof UserStoppedException || t.getClass().getName().endsWith("UserStoppedException")) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /**
     * 在 cause 链里找重复调用熔断 Error（{@code ToolLoopAbortedError}）。匹配口径同
     * {@link #isUserStop}：类名后缀 + cause 链（并发执行下它被包装成
     * {@code RuntimeException(cause=Error)}，必须把原始 Error 取回来抛）。
     *
     * @return 命中的 Error；未命中返回 null
     */
    private static Error loopAbortError(Throwable err) {
        for (Throwable t = err; t != null; t = t.getCause()) {
            if (t instanceof Error e && t.getClass().getName().endsWith("ToolLoopAbortedError")) {
                return e;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return null;
    }
}
