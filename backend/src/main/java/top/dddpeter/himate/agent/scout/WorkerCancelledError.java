package top.dddpeter.himate.agent.scout;

/**
 * 可写子代理被取消的硬终止信号（PLAN-WRITABLE-SUBAGENT 复审 B1）。
 *
 * <p><b>为什么是 Error 而不是 RuntimeException</b>：langchain4j 的工具执行链
 * {@code catch(Exception)}，RuntimeException 会被吞成 error result 喂回模型——
 * agent 循环<b>不会死</b>，模型收到一句错误文本后继续下一轮，幽灵仍会烧 token。
 * {@code Error} 穿透 {@code catch(Exception)}（与 {@code ToolLoopAbortedError} 同款机制），
 * 才能沿子代理自己的 agent 循环一路上翻，硬终止。
 *
 * <p>抛点：{@link WorkerStopGuard} 每次工具调用前查取消登记表，命中即抛本异常——
 * 幽灵子代理在下一个工具边界自杀，且<b>工具不会真正执行</b>（副作用被彻底挡住）。
 */
public class WorkerCancelledError extends Error {

    public WorkerCancelledError(String workerId) {
        super("可写子代理已被取消（派发方超时/中断），工具调用已拦截: workerId=" + workerId);
    }
}
