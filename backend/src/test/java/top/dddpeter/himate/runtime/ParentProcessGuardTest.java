package top.dddpeter.himate.runtime;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 父进程守卫单测：不真退（覆盖 exitNow 记录调用），只验证判定逻辑与启用条件。
 *
 * <p>探针进程用当前 JVM 的 pid——它必然存活，用来模拟「父进程还在」；
 * 消失场景用一个几乎不可能存在的极大 pid（Linux 上远超默认 pid_max 4194304）。
 *
 * <p>探测手段按平台：Linux 读 /proc；Windows 等无 /proc 的平台走 {@link ProcessHandle}。
 * 「壳被杀后守卫判定父进程消失」是本守卫存在的理由，用真实子进程在两个平台上各验一遍
 * （{@link #killedParentIsDetectedAsGone()}）；只有 /proc 才能表达的僵尸进程场景在 Linux 之外跳过。
 */
class ParentProcessGuardTest {

    /** 一定不存在的 pid：远超 Linux 默认 pid_max（4194304），不会被分配。 */
    private static final long ABSENT_PID = 9_999_999L;

    /** 可观测是否请求退出的守卫：不真退，只记一笔。 */
    private static final class ProbeGuard extends ParentProcessGuard {
        private int exitRequests;

        ProbeGuard(boolean enabled, long pid) {
            super(enabled, pid);
        }

        @Override
        void exitNow() {
            exitRequests++;
        }
    }

    /** 指定「启动时记下的父进程启动时间」，用于模拟 pid 被复用。 */
    private static final class ReusedPidGuard extends ParentProcessGuard {
        private final Long recordedStartTime;
        private int exitRequests;

        ReusedPidGuard(boolean enabled, long pid, Long recordedStartTime) {
            super(enabled, pid);
            this.recordedStartTime = recordedStartTime;
        }

        @Override
        Long parentStartTime() {
            return recordedStartTime;
        }

        @Override
        void exitNow() {
            exitRequests++;
        }
    }

    @Test
    void parentAliveMeansNoExit() {
        ProbeGuard guard = new ProbeGuard(true, ProcessHandle.current().pid());
        assertTrue(guard.active(), "开关开 + 有效 pid = 启用");
        assertFalse(guard.check(), "父进程存活时不得退出");
        assertEquals(0, guard.exitRequests, "未请求退出");
    }

    @Test
    void parentGoneRequestsExit() {
        ProbeGuard guard = new ProbeGuard(true, ABSENT_PID);
        assertTrue(guard.check(), "check 是纯判定：父进程消失时返回 true（不自己退出）");
        assertEquals(0, guard.exitRequests, "check 不直接退出，退出由 tick 负责");
        guard.tick();
        assertEquals(1, guard.exitRequests, "tick 判定到父死才真正请求退出");
    }

    @Test
    void tickIsSilentWhenParentAlive() {
        ProbeGuard guard = new ProbeGuard(true, ProcessHandle.current().pid());
        guard.tick();
        assertEquals(0, guard.exitRequests, "父进程存活时巡检不得退出");
    }

    @Test
    void disabledByDefaultDoesNothing() {
        // 默认配置（enabled=false）：dev 环境 mvn spring-boot:run 不受影响
        ProbeGuard guard = new ProbeGuard(false, ABSENT_PID);
        assertFalse(guard.active(), "开关关时守卫不激活");
        assertFalse(guard.check(), "未启用时即使父进程不存在也不退出");
        assertEquals(0, guard.exitRequests);
    }

    @Test
    void missingParentPidKeepsGuardInactive() {
        // 开关开了但拿不到父 pid（环境变量缺失/非法）：不启用，避免误杀 dev
        ProbeGuard guard = new ProbeGuard(true, 0L);
        assertFalse(guard.active(), "无有效父 pid 时守卫不激活");
        assertFalse(guard.check());
        assertEquals(0, guard.exitRequests);
    }

    @Test
    void parsePidRejectsDirtyValues() {
        assertEquals(0L, ParentProcessGuard.parsePid(null), "缺失按 0");
        assertEquals(0L, ParentProcessGuard.parsePid(""), "空串按 0");
        assertEquals(0L, ParentProcessGuard.parsePid("   "), "纯空白按 0");
        assertEquals(0L, ParentProcessGuard.parsePid("abc"), "非数字按 0");
        assertEquals(0L, ParentProcessGuard.parsePid("-5"), "负数按 0");
        assertEquals(0L, ParentProcessGuard.parsePid("0"), "0 按 0");
        assertEquals(4242L, ParentProcessGuard.parsePid("4242"), "正常 pid 原样");
        assertEquals(4242L, ParentProcessGuard.parsePid("  4242  "), "两侧空白容忍");
    }

    @Test
    void pidExistenceProbeMatchesReality() {
        long self = ProcessHandle.current().pid();
        assertTrue(ParentProcessGuard.parentPidExists(self), "当前进程必然存在");
        assertFalse(ParentProcessGuard.parentPidExists(ABSENT_PID), "超大 pid 不存在");
        // pid<=0 视为无法判定 → 保守当存活，避免误退
        assertTrue(ParentProcessGuard.parentPidExists(0L), "pid=0 保守视为存活");
    }

    /** 起一个会一直跑的子进程当「桌面壳」；两个平台各给一条命令。 */
    private static Process startShellStandIn() throws Exception {
        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        return new ProcessBuilder(windows
                ? new String[]{"cmd", "/c", "ping -n 60 127.0.0.1 > NUL"}
                : new String[]{"sleep", "60"}).start();
    }

    @Test
    void killedParentIsDetectedAsGone() throws Exception {
        // 守卫存在的理由：桌面壳被强杀后，后端要能发现并自行退出。
        // 用真实子进程扮演壳——守卫启动时它在，杀掉后守卫必须判定「父进程已消失」。
        Process shell = startShellStandIn();
        try {
            long shellPid = shell.pid();
            ProbeGuard guard = new ProbeGuard(true, shellPid);
            assertTrue(guard.active());
            assertFalse(guard.check(), "壳还活着时不得判定退出");
            assertEquals(0, guard.exitRequests);
            guard.tick();
            assertEquals(0, guard.exitRequests, "壳还活着时巡检不得退出");

            shell.destroyForcibly();
            assertTrue(shell.waitFor(10, java.util.concurrent.TimeUnit.SECONDS), "壳应已退出");

            assertTrue(guard.check(), "壳被杀后必须判定父进程消失");
            guard.tick();
            assertEquals(1, guard.exitRequests, "壳被杀后巡检必须请求退出");
        } finally {
            shell.destroyForcibly();
        }
    }

    @Test
    void startTimeReadableForLiveProcessButNotForAbsent() {
        long self = ProcessHandle.current().pid();
        Long mine = ParentProcessGuard.startTimeOf(self);
        // 两个平台都读得到启动时间（Linux 读 /proc/<pid>/stat，Windows 走 ProcessHandle）：
        // 它是识破「pid 被复用」的依据
        assertNotNull(mine, "当前进程的启动时间必须读得到");
        assertEquals(mine, ParentProcessGuard.startTimeOf(self), "同一进程启动时间稳定不变");
        assertNull(ParentProcessGuard.startTimeOf(ABSENT_PID), "不存在进程读不到启动时间");
        assertNull(ParentProcessGuard.startTimeOf(0L), "pid<=0 直接 null");
    }

    @Test
    void zombieParentIsDetectedAsGone() throws Exception {
        // 僵尸父进程：进程已死但未被回收，/proc 目录仍在、starttime 照旧可读。
        // 壳被 SIGKILL 后当 init 不 reap 时就是这副样子——只看目录存在会误判健在而永不退出。
        // 只有 /proc 能表达进程状态，无 /proc 的平台（Windows 走 ProcessHandle，已退出的进程
        // 直接观测为不存在）没有对应场景。平台判定复用生产的口径：不能自己查目录是否存在
        // ——Windows 上 /proc 会解析到盘符根目录，那里碰巧有个同名目录时就会误判。
        org.junit.jupiter.api.Assumptions.assumeTrue(ParentProcessGuard.hasProc(), "僵尸进程场景仅 Linux");
        //
        // 必须由外部进程制造僵尸：Java 自己的 Process 有 reaper 线程会立即 waitpid，
        // 子进程根本留不住僵尸态（那样测试会静默走跳过分支，等于没测）。
        // python 起一个子进程后不 wait 直接退出 → 该子进程成僵尸，python 退出时它被 init 收养。
        Process maker = new ProcessBuilder("python3", "-c",
                "import os,time,sys\n"
                        + "pid=os.fork()\n"
                        + "if pid==0: os._exit(0)\n"
                        + "print(pid, flush=True)\n"
                        + "time.sleep(8)\n").start();
        long zombiePid;
        try (var in = new java.io.BufferedReader(
                new java.io.InputStreamReader(maker.getInputStream()))) {
            String line = in.readLine();
            if (line == null) {
                maker.destroyForcibly();
                return; // 无 python3 或无 fork：无法制造僵尸，跳过
            }
            zombiePid = Long.parseLong(line.trim());
        }

        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && !ParentProcessGuard.isZombie(zombiePid)) {
            Thread.sleep(20);
        }
        try {
            assertTrue(ParentProcessGuard.isZombie(zombiePid), "前置条件：必须真的造出僵尸进程");
            assertTrue(ParentProcessGuard.parentPidExists(zombiePid), "僵尸的 /proc 目录仍然存在");
            assertNotNull(ParentProcessGuard.startTimeOf(zombiePid), "僵尸 starttime 照旧可读");

            ProbeGuard guard = new ProbeGuard(true, zombiePid);
            assertFalse(guard.parentAlive(), "僵尸父进程 = 不可用 = 该退出");
            guard.tick();
            assertEquals(1, guard.exitRequests, "僵尸父进程必须触发退出");
        } finally {
            maker.destroyForcibly();
        }
    }

    @Test
    void reusedPidIsDetectedAsParentGone() {
        // pid 复用防御：壳死后内核把同一 pid 分配给新进程，目录又出现。
        // 用「当前进程 + 与之不符的启动时间」模拟该场景：pid 存在但已不是同一条命。
        long self = ProcessHandle.current().pid();
        Long mine = ParentProcessGuard.startTimeOf(self);
        if (mine == null) {
            return; // 非 Linux（无 /proc）：此防御不适用，跳过
        }
        ReusedPidGuard guard = new ReusedPidGuard(true, self, mine + 12345L);
        assertTrue(guard.active());
        assertFalse(guard.parentAlive(), "启动时间不符 = pid 已被复用 = 原父进程已死");
        guard.tick();
        assertEquals(1, guard.exitRequests, "tick 判定到父已死才请求退出");
    }
}
