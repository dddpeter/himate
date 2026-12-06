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
 * StreamFinale 两段语义：detach（摘挂件）/release（放锁+终态）各自幂等、
 * abort 只 detach 不放锁、看门狗到点强制 INTERRUPTED 且与自然收尾互不覆盖。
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
    void abort只detach不放锁并登记看门狗() {
        FakeScheduler sched = new FakeScheduler();
        List<String> log = new ArrayList<>();
        StreamFinale f = newFinale(sched, log, (status, error) -> log.add("release:" + status));

        assertTrue(f.abort());
        assertEquals(List.of("detach"), log, "abort 绝不放锁");
        assertEquals(StreamFinale.WATCHDOG_DELAY_MS, sched.delayMs);
        assertTrue(f.isDetached());
        assertFalse(f.isReleased());
    }

    @Test
    void 看门狗到点强制INTERRUPTED且自然收尾被幂等拦下() {
        FakeScheduler sched = new FakeScheduler();
        List<String> log = new ArrayList<>();
        StreamFinale f = newFinale(sched, log, (status, error) -> log.add("release:" + status));

        f.abort();
        sched.runScheduled(); // 30 分钟到点
        assertEquals(List.of("detach", "release:INTERRUPTED"), log);

        // 幽灵流此刻才自然收尾：release 已被看门狗吃掉，终态不再覆盖
        f.finish();
        assertEquals(List.of("detach", "release:INTERRUPTED"), log);
    }

    @Test
    void 自然先收尾时看门狗空转() {
        FakeScheduler sched = new FakeScheduler();
        List<String> log = new ArrayList<>();
        StreamFinale f = newFinale(sched, log, (status, error) -> log.add("release:" + status));

        f.abort();
        f.finish(); // 幽灵流在 30 分钟内自然结束了
        sched.runScheduled(); // 看门狗到点
        assertEquals(List.of("detach", "release:COMPLETED"), log, "自然收尾的真实终态保留，看门狗空转");
    }

}
