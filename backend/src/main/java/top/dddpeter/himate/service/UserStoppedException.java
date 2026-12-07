package top.dddpeter.himate.service;

/**
 * 用户停止信号：工具边界抛出即终止 agent 循环（真停止语义）。
 *
 * <p>工具执行占着 langchain4j agent 循环线程，本异常从工具方法抛出经
 * {@code Future.get()} 以 ExecutionException 包装上翻，{@code onCompleteResponse}
 * 中断、{@code onError(Throwable)} 收到——HiMateService.onError 识别后走
 * 「回合标 INTERRUPTED + 立即放锁」专路（与预算耗尽/瞬态失败并列的第三种收尾）。
 *
 * <p>消息刻意人话且稳定（前端展示 + 测试断言）：不带句号，与工具回执风格一致。
 */
public class UserStoppedException extends RuntimeException {

    public UserStoppedException() {
        super("用户已停止本回合");
    }
}
