package top.dddpeter.himate.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * 单个流式回合的收尾控制：detach（摘挂件）与 release（放锁+回合终态）两段分离，各自幂等。
 *
 * <p>治 SSE 5 分钟超时的幽灵流：此前超时收尾执行完整 finisher——放锁+回合标 COMPLETED，
 * 但底层 TokenStream 无任何取消机制、继续在后台生成。新请求随即拿到已放的锁 → 新旧两个
 * agent 循环并发写同一 AutoCompactingChatMemory（交错序列触发「messages 参数非法」），
 * 且仍在生成的回合被写死 COMPLETED（真实终态丢失）。现在超时路径（{@link #abort()}）只
 * detach——hub/轮次追踪/确认通知器全部摘除，锁与回合终态留给幽灵流自己的自然收尾
 * （{@link #finish()}）；期间新请求正确得到「会话忙→观看」而不是并发写。
 *
 * <p>安全阀：{@link #abort()} 时登记看门狗，到点仍未自然收尾（上游挂死）则强制 release
 * 并把回合标 INTERRUPTED，防会话锁永久泄漏。
 */
public final class StreamFinale {

    private static final Logger log = LoggerFactory.getLogger(StreamFinale.class);

    /** 看门狗延迟：给自然收尾留足余量，同时不至于让会话锁卡半天。 */
    static final long WATCHDOG_DELAY_MS = 30 * 60 * 1000L;

    private final Runnable detachTask;
    /** (status, error)：status 用 AgentTurnStore 终态常量；error 可空。 */
    private final BiConsumer<String, String> releaseTask;
    private final ScheduledExecutorService watchdogExecutor;
    private final String turnId;
    private final AtomicBoolean detached = new AtomicBoolean();
    private final AtomicBoolean released = new AtomicBoolean();

    public StreamFinale(String turnId, ScheduledExecutorService watchdogExecutor,
                        Runnable detachTask, BiConsumer<String, String> releaseTask) {
        this.turnId = turnId;
        this.watchdogExecutor = watchdogExecutor;
        this.detachTask = detachTask;
        this.releaseTask = releaseTask;
    }

    /** 自然收尾：detach + release(COMPLETED 兜底)。onError 先写的 FAILED 被终态单向保护拦下。 */
    public void finish() {
        detach();
        release(top.dddpeter.himate.db.AgentTurnStore.COMPLETED, null);
    }

    /**
     * 超时摘除：只 detach 并登记看门狗——绝不放锁、绝不写终态。
     * 调用方（abortStream）保留 streamFinishers 条目：幽灵流仍是锁与终态的所有者，
     * 自然收尾经所有权校验（{@code remove(sessionId, finale)}）放锁并写真实终态；
     * 仅当条目被新流顶替时，迟到的自然收尾才被校验拦下。
     */
    public boolean abort() {
        if (!detach()) {
            return false;
        }
        scheduleWatchdog();
        return true;
    }

    /** 摘挂件（幂等）。返回是否本次首次生效。 */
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

    private void scheduleWatchdog() {
        try {
            watchdogExecutor.schedule(() -> {
                if (release(top.dddpeter.himate.db.AgentTurnStore.INTERRUPTED,
                        "超时摘除后长时间未自然收尾，看门狗强制终结")) {
                    log.warn("看门狗强制释放幽灵流: turnId={}", turnId);
                }
            }, WATCHDOG_DELAY_MS, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            log.warn("看门狗登记失败（跳过）: turnId={} error={}", turnId, e.getMessage());
        }
    }
}
