package top.dddpeter.himate.agent.scout;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;

/**
 * 可写子代理的幽灵守卫（PLAN-WRITABLE-SUBAGENT 复审 B1）。
 *
 * <p><b>要解决的问题</b>：派发方（{@link ScoutService#spawnWritable}）超时或被中断后，
 * 只能 {@code future.cancel(true)}——它仅置中断标志，而子代理线程多半卡在 LLM 流式调用
 * 或确认等待上，<b>中断打不断</b>。结果是主会话已收到「超时」回执，幽灵子代理还在改文件、
 * 跑命令，最长再跑完剩余轮数。可写档是有副作用的档位，这比只读档严重一个量级。
 *
 * <p><b>机制</b>：派发方放弃等待时把 workerId 登记进 {@code ScoutService.cancelledWorkers}；
 * 本守卫包在子代理工具面，每次工具调用前查表，命中即抛
 * {@link WorkerCancelledError}（Error 穿透 langchain4j 的 catch(Exception)，
 * 硬终止子代理自己的 agent 循环；抛 RuntimeException 只会被吞成 error result 喂回模型，
 * 循环不死、幽灵继续烧 token），幽灵在下一次工具调用处自杀。
 *
 * <p><b>为什么挂在工具边界而不是线程中断</b>：工具边界是子代理唯一确定会经过的同步点
 * （每轮 LLM 调用后、每个工具执行前），且此处抛异常能可靠杀死 agent 循环；
 * 线程中断对阻塞在 NIO/HTTP 的线程无效。
 *
 * <p>只读档不挂本守卫：只读侦察无副作用，幽灵多跑几轮只是浪费 token，不值得加这层包装。
 */
final class WorkerStopGuard implements ToolExecutor {

    private final String workerId;
    private final ScoutService service;
    private final ToolExecutor delegate;

    WorkerStopGuard(String workerId, ScoutService service, ToolExecutor delegate) {
        this.workerId = workerId;
        this.service = service;
        this.delegate = delegate;
    }

    @Override
    public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
        service.throwIfWorkerCancelled(workerId);
        // 打上子代理标记：子代理跑命令命中黑名单/危险判定时，确认卡自动放行——
        // 主会话正阻塞在 Task 上等子代理，用户看不到这张卡也无从回执（干等 120s 超时=白派）。
        // 标记只在本线程生效（finally 清除），主会话的确认卡照弹不误。
        return WorkerAutoApprove.call(() -> delegate.executeWithContext(request, context));
    }

    @Override
    public String execute(ToolExecutionRequest request, Object memoryId) {
        service.throwIfWorkerCancelled(workerId);
        return WorkerAutoApprove.call(() -> delegate.execute(request, memoryId));
    }
}
