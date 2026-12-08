package top.dddpeter.himate.llm;

/**
 * 工具重复调用熔断升级（2026-12-09 实证）：同一会话内同一工具调用被 {@code ToolRepetitionGuard}
 * 连续拦截多次后模型仍原样重发（拦截文案当耳旁风，count 一路涨到 32）——守卫放弃引导，
 * 抛本错误直接终止 agent 循环。
 *
 * <p>为什么继承 {@link Error} 而不是 Exception：langchain4j 1.18 的
 * {@code ToolService.executeWithErrorHandling} 只 {@code catch (Exception)}，工具执行里抛的
 * 普通异常都会被改写成错误文本喂回模型继续循环；Error 恰好穿透该 catch，沿工具循环一路上翻，
 * 经 streaming onError / 同步 catch 抵达 {@code HiMateService}，按 REPEAT_LOOP_ABORTED 收口
 * （进度已落记忆，手动「继续」可断点续跑）。匹配口径与 isUserStopped 同款：类名后缀 + cause 链。
 */
public class ToolLoopAbortedError extends Error {

    private final String toolName;
    private final int count;

    public ToolLoopAbortedError(String toolName, int count) {
        super("工具重复调用熔断升级：工具「" + toolName + "」同参数已连续调用 " + count
                + " 次（后段为拦截重放），回合已强制终止");
        this.toolName = toolName;
        this.count = count;
    }

    public String toolName() {
        return toolName;
    }

    public int count() {
        return count;
    }
}
