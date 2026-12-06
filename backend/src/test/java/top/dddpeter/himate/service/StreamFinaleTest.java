package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * StreamFinale 三段语义：abort（幽灵期轻量登记，不摘挂件不放锁）/detach（完整摘除）/
 * release（放锁+终态）各自幂等；看门狗到点补 detach 并强制 INTERRUPTED，与自然收尾互不覆盖。
 */
class StreamFinaleTest {

    /** 捕获调度任务的假执行器：任务不真排队，测试手动触发。 */
    private static final class FakeScheduler extends java.util.concurrent.ScheduledThreadPoolExecutor {
        Runnable lastCommand;
        long delayMs = -1;

        FakeScheduler() {
            super(0);
        }

        @Override public java.util.concurrent.ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            this.lastCommand = command;
            this.delayMs = delay;
            // 命令本身不真入队（Long.MAX_VALUE 纳秒后才跑），由测试手动 runScheduled() 触发
            return super.schedule(() -> { }, Long.MAX_VALUE, TimeUnit.NANOSECONDS);
        }

        void runScheduled() {
            Runnable r = lastCommand;
            lastCommand = null;
            if (r != null) {
                r.run();
            }
        }
    }

    private static StreamFinale newFinale(FakeScheduler sched, List<String> log,
                                          java.util.function.BiConsumer<String, String> releaseTask) {
        return new StreamFinale("turn-1", sched,
                () -> log.add("abort"),
                () -> log.add("detach"),
                releaseTask);
    }

    @Test
    void detach与release各自幂等() {
        FakeScheduler sched = new FakeScheduler();
        List<String> log = new ArrayList<>();
        StreamFinale f = newFinale(sched, log, (status, error) -> log.add("release:" + status));

        assertTrue(f.detach());
        assertFalse(f.detach(), "二次 detach 应空转");
        assertEquals(1, log.size());

        assertTrue(f.release(top.dddpeter.himate.db.AgentTurnStore.COMPLETED, null));
        assertFalse(f.release(top.dddpeter.himate.db.AgentTurnStore.FAILED, "x"), "二次 release 应空转");
        assertEquals(List.of("detach", "release:COMPLETED"), log, "release 只吃第一次的 status");
    }

    @Test
    void finish走COMPLETED兜底且不登记看门狗() {
        FakeScheduler sched = new FakeScheduler();
        List<String> log = new ArrayList<>();
        StreamFinale f = newFinale(sched, log, (status, error) -> log.add("release:" + status));

        f.finish();
        assertEquals(List.of("detach", "release:COMPLETED"), log);
        assertEquals(-1, sched.delayMs, "自然收尾不需要看门狗");
    }

    @Test
    void abort只跑轻量任务不摘挂件不放锁并登记看门狗() {
        FakeScheduler sched = new FakeScheduler();
        List<String> log = new ArrayList<>();
        StreamFinale f = newFinale(sched, log, (status, error) -> log.add("release:" + status));

        assertTrue(f.abort());
        assertFalse(f.abort(), "二次 abort 应空转");
        assertEquals(List.of("abort"), log, "幽灵流保活：abort 不摘挂件（幽灵期 hub/追踪器/通知器全留）");
        assertEquals(StreamFinale.WATCHDOG_DELAY_MS, sched.delayMs);
        assertFalse(f.isDetached(), "abort 不执行完整摘除");
        assertFalse(f.isReleased(), "abort 绝不放锁");
    }

    @Test
    void 看门狗到点补detach并强制INTERRUPTED且自然收尾被幂等拦下() {
        FakeScheduler sched = new FakeScheduler();
        List<String> log = new ArrayList<>();
        StreamFinale f = newFinale(sched, log, (status, error) -> log.add("release:" + status));

        f.abort();
        sched.runScheduled(); // 30 分钟到点
        assertEquals(List.of("abort", "detach", "release:INTERRUPTED"), log,
                "看门狗强制终结时必须补上完整摘除（abort 已不摘挂件），否则 hub/追踪器泄漏");

        // 幽灵流此刻才自然收尾：release 已被看门狗吃掉，终态不再覆盖
        f.finish();
        assertEquals(List.of("abort", "detach", "release:INTERRUPTED"), log);
    }

    @Test
    void 自然先收尾时看门狗空转() {
        FakeScheduler sched = new FakeScheduler();
        List<String> log = new ArrayList<>();
        StreamFinale f = newFinale(sched, log, (status, error) -> log.add("release:" + status));

        f.abort();
        f.finish(); // 幽灵流在 30 分钟内自然结束了
        sched.runScheduled(); // 看门狗到点
        assertEquals(List.of("abort", "detach", "release:COMPLETED"), log, "自然收尾的真实终态保留，看门狗空转");
    }

    @Test
    void abortTask抛异常不阻断看门狗登记() {
        FakeScheduler sched = new FakeScheduler();
        List<String> log = new ArrayList<>();
        StreamFinale f = new StreamFinale("turn-1", sched,
                () -> { throw new IllegalStateException("boom"); },
                () -> log.add("detach"),
                (status, error) -> log.add("release:" + status));

        assertTrue(f.abort(), "轻量任务抛异常也要登记看门狗");
        assertEquals(StreamFinale.WATCHDOG_DELAY_MS, sched.delayMs);
        f.finish();
        assertEquals(List.of("detach", "release:COMPLETED"), log);
    }

    @Test
    void abandonAfter按指定延迟登记宽限看门狗() {
        FakeScheduler sched = new FakeScheduler();
        List<String> log = new ArrayList<>();
        StreamFinale f = newFinale(sched, log, (status, error) -> log.add("release:" + status));

        assertTrue(f.abandonAfter(100L));
        assertEquals(100L, sched.delayMs, "宽限看门狗用调用方指定的延迟");
        assertFalse(f.abandonAfter(1), "与 abort 共用同一 CAS：二次登记空转");
        assertFalse(f.isDetached() || f.isReleased(), "abandonAfter 只登记，不立即摘除/放锁");
    }

    @Test
    void 宽限看门狗到点强制终结且自然收尾被幂等拦下() {
        FakeScheduler sched = new FakeScheduler();
        List<String> log = new ArrayList<>();
        StreamFinale f = newFinale(sched, log, (status, error) -> log.add("release:" + status));

        f.abandonAfter(100);
        sched.runScheduled(); // 宽限期到点，幽灵流仍未收尾
        assertEquals(List.of("abort", "detach", "release:INTERRUPTED"), log,
                "宽限看门狗强制终结时必须补上完整摘除，否则 hub/追踪器泄漏");

        f.finish(); // 幽灵流此刻才自然收尾
        assertEquals(List.of("abort", "detach", "release:INTERRUPTED"), log, "终态单向保护不被覆盖");
    }

    @Test
    void 宽限期内自然收尾时看门狗空转() {
        FakeScheduler sched = new FakeScheduler();
        List<String> log = new ArrayList<>();
        StreamFinale f = newFinale(sched, log, (status, error) -> log.add("release:" + status));

        f.abandonAfter(100);
        f.finish(); // 宽限窗内自然结束
        sched.runScheduled(); // 看门狗到点
        assertEquals(List.of("abort", "detach", "release:COMPLETED"), log, "自然收尾的真实终态保留，看门狗空转");
    }

}
