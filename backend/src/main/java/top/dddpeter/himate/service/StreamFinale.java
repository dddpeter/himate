package top.dddpeter.himate.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * 单个流式回合的收尾控制：abort（幽灵期轻量登记）、detach（真正结束的完整摘除）与
 * release（放锁+回合终态）三段分离，各自幂等。
 *
 * <p>治 SSE 5 分钟超时的幽灵流：此前超时收尾执行完整 finisher——放锁+回合标 COMPLETED，
 * 但底层 TokenStream 无任何取消机制、继续在后台生成。新请求随即拿到已放的锁 → 新旧两个
 * agent 循环并发写同一 AutoCompactingChatMemory（交错序列触发「messages 参数非法」），
 * 且仍在生成的回合被写死 COMPLETED（真实终态丢失）。超时路径（{@link #abort()}）改为
 * <b>幽灵流保活</b>：不摘任何挂件——hub/轮次追踪/确认通知器/任务供给器全部留下，重连的
 * 观看窗口继续收实时事件（不再秒收 done 假终态）、预算表继续真实落库；锁与回合终态留给
 * 幽灵流自己的自然收尾（{@link #finish()}，同步执行完整摘除）；期间新请求正确得到
 * 「会话忙→观看」而不是并发写。
 *
 * <p>安全阀：{@link #abort()} 时登记看门狗，到点仍未自然收尾（上游挂死）则强制 detach+
 * release 并把回合标 INTERRUPTED，防会话锁永久泄漏。
 */
public final class StreamFinale {

    private static final Logger log = LoggerFactory.getLogger(StreamFinale.class);

    /** 看门狗延迟：给自然收尾留足余量，同时不至于让会话锁卡半天。 */
    static final long WATCHDOG_DELAY_MS = 30 * 60 * 1000L;

    private final String turnId;
    private final ScheduledExecutorService watchdogExecutor;
    /** 幽灵期轻量任务（超时路径，一次性）：刻意不摘挂件，占位给未来幽灵期降级逻辑。 */
    private final Runnable abortTask;
    /** 真正结束时的完整摘除（一次性）：摘 hub/轮次追踪/确认通知器/任务供给器等全部挂件。 */
    private final Runnable detachTask;
    /** (status, error)：status 用 AgentTurnStore 终态常量；error 可空。 */
    private final BiConsumer<String, String> releaseTask;
    private final AtomicBoolean aborted = new AtomicBoolean();
    private final AtomicBoolean detached = new AtomicBoolean();
    private final AtomicBoolean released = new AtomicBoolean();

    public StreamFinale(String turnId, ScheduledExecutorService watchdogExecutor,
                        Runnable abortTask, Runnable detachTask, BiConsumer<String, String> releaseTask) {
        this.turnId = turnId;
        this.watchdogExecutor = watchdogExecutor;
        this.abortTask = abortTask;
        this.detachTask = detachTask;
        this.releaseTask = releaseTask;
    }

    /** 自然收尾：完整摘除 + release(COMPLETED 兜底)。onError 先写的 FAILED 被终态单向保护拦下。 */
    public void finish() {
        detach();
        release(top.dddpeter.himate.db.AgentTurnStore.COMPLETED, null);
    }

    /**
     * 超时登记：跑一次幽灵期轻量任务并登记看门狗——<b>不摘挂件、绝不放锁、绝不写终态</b>。
     * 调用方（abortStream）保留 streamFinishers 条目：幽灵流仍是锁与终态的所有权人，
     * 自然收尾经 finish() 同步执行完整摘除；仅当条目被新流顶替时，迟到的自然收尾才被
     * 所有权校验（{@code remove(sessionId, finale)}）拦下。
     */
    public boolean abort() {
        if (!aborted.compareAndSet(false, true)) {
            return false;
        }
        try {
            abortTask.run();
        } catch (Exception e) {
            log.warn("幽灵流轻量收尾任务失败（忽略）: turnId={} error={}", turnId, e.getMessage());
        }
        scheduleWatchdog(WATCHDOG_DELAY_MS, "超时摘除后长时间未自然收尾，看门狗强制终结");
        return true;
    }

    /**
     * 用户停止后的废弃登记：给底层幽灵流一个短宽限窗（到点仍未自然收尾则强制 detach+
     * release(INTERRUPTED)），锁与 hub 最多再占用 delayMs。与 {@link #abort()} 共用同一
     * CAS 守卫与看门狗，二者只生效先到者；宽限期内自然收尾（finish 经所有权校验生效）
     * 则看门狗到点空转（detach/release 已幂等生效过）。
     */
    public boolean abandonAfter(long delayMs) {
        if (!aborted.compareAndSet(false, true)) {
            return false;
        }
        try {
            abortTask.run();
        } catch (Exception e) {
            log.warn("幽灵流轻量收尾任务失败（忽略）: turnId={} error={}", turnId, e.getMessage());
        }
        scheduleWatchdog(delayMs, "用户停止后宽限期结束，看门狗强制终结余热流");
        return true;
    }

    /** 完整摘除挂件（幂等）。返回是否本次首次生效。 */
    public boolean detach() {
        if (!detached.compareAndSet(false, true)) {
            return false;
        }
        detachTask.run();
        return true;
    }

    /** 放锁+回合终态（幂等）。status/error 仅首次生效那次被使用。 */
    public boolean release(String status, String error) {
        if (!released.compareAndSet(false, true)) {
            return false;
        }
        releaseTask.accept(status, error);
        return true;
    }

    public boolean isReleased() {
        return released.get();
    }

    public boolean isDetached() {
        return detached.get();
    }

    private void scheduleWatchdog(long delayMs, String reason) {
        try {
            watchdogExecutor.schedule(() -> {
                // abort 不再摘挂件，看门狗强制终结时必须补上完整摘除，否则 hub/追踪器泄漏
                detach();
                if (release(top.dddpeter.himate.db.AgentTurnStore.INTERRUPTED, reason)) {
                    log.warn("看门狗强制释放幽灵流: turnId={} reason={}", turnId, reason);
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            log.warn("看门狗登记失败（跳过）: turnId={} error={}", turnId, e.getMessage());
        }
    }
}
