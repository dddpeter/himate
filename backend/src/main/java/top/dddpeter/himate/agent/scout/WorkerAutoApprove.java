package top.dddpeter.himate.agent.scout;

import java.util.function.Supplier;

/**
 * 子代理确认自动放行标记（PLAN-WRITABLE-SUBAGENT 复审遗留项）。
 *
 * <p><b>要解决的问题</b>：可写子代理跑命令时若命中 Shell 黑名单/危险判定，会弹确认卡等用户拍板。
 * 但主会话此刻正阻塞在 {@code Task} 调用上等子代理返回——用户在 UI 上看不到这张卡，
 * 也无从回执，子代理只能干等到确认超时（120s）才被判拒，可写档等于「白派」。
 *
 * <p><b>机制</b>：子代理工具执行前打上 ThreadLocal 标记（工具边界与 LLM 调用在同一线程），
 * {@link top.dddpeter.himate.tools.ShellConfirmService#request} 检测到标记即
 * <b>自动批准</b>，并照常落审计（审批记录仍可查，只是来源是子代理而非用户）。
 *
 * <p><b>安全边界</b>：
 * <ul>
 *   <li>只对<b>子代理线程</b>生效——主会话的确认卡照弹不误；</li>
 *   <li>只放行「确认卡」这一层，<b>不绕过</b> Shell 黑名单与危险判定本身
 *       （命令仍会被 {@code ShellGuard} 记录与告警）；</li>
 *   <li>落审计：审批记录标记来源为子代理，事后可追溯谁批准的。</li>
 * </ul>
 *
 * <p>不用 ThreadLocal 的替代方案（把 sessionId 传进 ShellTools）会污染主链路签名；
 * ThreadLocal 只在工具执行栈内生效，天然不外泄。
 */
public final class WorkerAutoApprove {

    /** 当前线程是否处于子代理工具执行中（自动放行生效）。 */
    private static final ThreadLocal<Boolean> IN_WORKER = new ThreadLocal<>();

    private WorkerAutoApprove() {
    }

    /** 标记当前线程为子代理工具执行（自动放行生效）。 */
    public static void enter() {
        IN_WORKER.set(Boolean.TRUE);
    }

    /** 清除标记（必须 finally 调用，否则线程池复用会串味）。 */
    public static void exit() {
        IN_WORKER.remove();
    }

    /** 当前线程是否在子代理内（供确认服务判定是否自动放行）。 */
    public static boolean active() {
        return Boolean.TRUE.equals(IN_WORKER.get());
    }

    /**
     * 在子代理标记下执行一段逻辑（自动 try/finally 清标记）。
     *
     * @param supplier 被包裹的逻辑（工具执行）
     */
    public static <T> T call(Supplier<T> supplier) {
        enter();
        try {
            return supplier.get();
        } finally {
            exit();
        }
    }
}
