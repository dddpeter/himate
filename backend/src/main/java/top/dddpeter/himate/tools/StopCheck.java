package top.dddpeter.himate.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.dddpeter.himate.service.StopSignalRegistry;
import top.dddpeter.himate.service.UserStoppedException;

/**
 * 工具层停止检查门面：全部 @Tool 方法入口（与长任务循环内）统一走这里。
 *
 * <p>语义（真停止）：用户 {@code cancelStream} 置位停止信号后，下一个进入的工具立即抛
 * {@link UserStoppedException}——异常沿 langchain4j 工具执行链上翻（Future.get →
 * ExecutionException），杀死 agent 循环，onError 收到后回合标 INTERRUPTED、锁即刻释放。
 *
 * <p>判空口径与既有工具一致：memoryId 为 null（无会话上下文的调用，如 Cron 执行器）
 * 不检查——停止信号只属于「交互中会被用户停止的回合」。
 *
 * <p>循环内检查点：长任务工具（shell 进程等待、grep 目录遍历）在循环/等待处补
 * {@link #throwIfStopped}，让一次数十秒的工具调用内部也能被停掉。
 */
public final class StopCheck {

    private static final Logger log = LoggerFactory.getLogger(StopCheck.class);

    private StopCheck() {
    }

    /** 工具类统一持有（Spring 注入后静态注册；null 时放行——纯单测环境无容器）。 */
    private static volatile StopSignalRegistry registry;

    /** Spring 装配后由任一工具类（FileToolsStopHook 配置类）调用一次。 */
    public static void bind(StopSignalRegistry registry) {
        StopCheck.registry = registry;
    }

    /** 入口检查：已停止即抛（工具方法第一行调用）。memoryId 为 null 放行。 */
    public static void throwIfStopped(Object memoryId) {
        if (memoryId == null || registry == null) {
            return;
        }
        String sid = memoryId.toString();
        if (registry.isStopped(sid)) {
            log.info("工具入口停止检查命中，终止 agent 循环: sessionId={}", sid);
            throw new UserStoppedException();
        }
    }

    /** 循环内检查点（不持有 memoryId 的循环体先取出 sid 再调）：同上。 */
    public static void throwIfStopped(String sessionId) {
        if (sessionId == null || registry == null) {
            return;
        }
        if (registry.isStopped(sessionId)) {
            log.info("工具循环停止检查命中，终止 agent 循环: sessionId={}", sessionId);
            throw new UserStoppedException();
        }
    }
}
