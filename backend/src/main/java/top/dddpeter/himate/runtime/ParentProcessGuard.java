package top.dddpeter.himate.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 父进程守卫（PLAN-DESKTOP 收尾）：桌面壳把本后端当 sidecar 拉起，壳被强杀/崩溃/终端
 * 关闭（SIGHUP）时 {@code RunEvent::Exit} 不触发，壳来不及 kill 子进程，本 JVM 就成了
 * 孤儿——继续占着 18089 起的端口段、攥着 SQLite，下次启动只能顺延端口，攒几个后端口段耗尽。
 *
 * <p>守卫生效判据：仅当显式启用或由桌面壳拉起时激活（{@code himate.parent-watch.enabled}，
 * 桌面壳通过环境变量 {@code HIMATE_PARENT_PID} 传入自己的 pid 并自动打开）。dev 环境
 * （{@code mvn spring-boot:run}）不启用，不受影响。
 *
 * <p>用独立守护线程而非 {@code @Scheduled}：本工程未开启 {@code @EnableScheduling}，
 * 依赖它会让守卫静默失效；单线程调度器自洽、启动即生效、不牵连全局配置。
 *
 * <p>退出走 {@link System#exit} 触发 JVM shutdown hook：Spring 上下文正常关闭、
 * SQLite 落盘、端口释放——比被 SIGKILL 安全。判据是父进程「不再可用」：进程消失、
 * 或变成僵尸、或 pid 已被别的进程复用（starttime 不符）。不看 ppid 是否变成 1：
 * 壳死后本进程可能被 init/subreaper 收养，那一刻就是要退出的信号。
 *
 * <p>探测手段按平台：有 {@code /proc}（Linux）读 {@code /proc/<pid>/stat}——能识破僵尸进程；
 * 没有 {@code /proc} 的平台（Windows，桌面版的主要运行环境）用 JDK 的 {@link ProcessHandle}，
 * 同样拿得到存活状态与启动时间。桌面壳在 Windows 上同样会注入父 pid，此前这一侧探测不到，
 * 壳被强杀后后端照样残留。
 */
@Component
public class ParentProcessGuard implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ParentProcessGuard.class);

    /** 桌面壳注入的父 pid 环境变量名（与 desktop/src-tauri/src/main.rs 对齐）。 */
    static final String ENV_PARENT_PID = "HIMATE_PARENT_PID";

    /** 巡检间隔：秒级足够，孤儿占端口的影响以「下次启动顺延」体现，不必毫秒级纠偏。 */
    private static final long CHECK_INTERVAL_SECONDS = 5L;

    /**
     * 是否按 {@code /proc} 探测（仅 Linux），否则走 {@link ProcessHandle}。
     * 按操作系统判定而不是看目录是否存在：Windows 上 {@code Path.of("/proc")} 解析到当前盘符
     * 根目录（如 {@code D:\proc}），该目录一旦存在就会被误认成 procfs，随后读不到任何
     * {@code <pid>/stat}，把活着的父进程判成已消失。
     */
    private static final boolean USE_PROC = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
            .startsWith("linux");

    private final boolean enabled;
    private final long parentPid;
    /** 启动时拓下的父进程内核启动时间，用于识破 pid 被复用的情形。 */
    private final Long recordedParentStartTime;

    public ParentProcessGuard(
            @Value("${himate.parent-watch.enabled:false}") boolean enabled,
            @Value("${himate.parent-watch.parent-pid:0}") long configuredPid) {
        this.enabled = enabled;
        this.parentPid = configuredPid > 0 ? configuredPid : parseEnvPid();
        this.recordedParentStartTime = this.parentPid > 0 ? startTimeOf(this.parentPid) : null;
    }

    /** 环境变量里的父 pid：解析失败按 0（= 未提供，守卫不激活）。 */
    static long parseEnvPid() {
        return parsePid(System.getenv(ENV_PARENT_PID));
    }

    /** 纯解析：空白/非数字一律 0，不抛异常（配置脏值不该拖垮启动）。 */
    static long parsePid(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            long pid = Long.parseLong(raw.trim());
            return pid > 0 ? pid : 0L;
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!active()) {
            return;
        }
        log.info("父进程守卫启用：监视桌面壳 pid={}，壳退出后本进程自动收尾", parentPid);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "parent-watch");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::tick, CHECK_INTERVAL_SECONDS,
                CHECK_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    /** 定时巡检一轮：父进程消失即退出。异常一律吞掉，守卫绝不能自己把服务搞挂。 */
    void tick() {
        try {
            if (check()) {
                exitNow();
            }
        } catch (RuntimeException e) {
            log.debug("父进程巡检异常（忽略，下轮继续）", e);
        }
    }

    /** 守卫生效：显式开关打开且拿得到有效父 pid。缺任一条件就不启用（dev 场景）。 */
    boolean active() {
        return enabled && parentPid > 0;
    }

    /**
     * 检查一轮，返回父进程是否已消失（= 该退出）。单测直接调，不触发真实退出。
     */
    boolean check() {
        if (!active() || parentAlive()) {
            return false;
        }
        log.warn("父进程（桌面壳 pid={}）已消失，后端自行退出以免成为孤儿占端口", parentPid);
        return true;
    }

    /**
     * 父进程是否仍存活（可服务）。无法判定时返回 {@code true}（宁可不动，不能误杀正在服务的进程）。
     */
    boolean parentAlive() {
        if (!parentPidExists(parentPid)) {
            return false;
        }
        if (isZombie(parentPid)) {
            // 僵尸：进程已死、只是还没被回收，/proc 目录仍在且 starttime 照旧可读。
            // 壳被 SIGKILL 后当 init 不 reap 时就是这副样子，只看目录会误判健在而永不退出。
            return false;
        }
        // pid 存在还要确认是同一条命：壳死后 pid 可能被内核回收复用，新进程占同一 pid
        // 时目录又出现，只看存在性会误判父进程健在而永不退出。启动时间不同 = 已被复用。
        Long recorded = parentStartTime();
        if (recorded != null) {
            Long now = startTimeOf(parentPid);
            if (now != null && !now.equals(recorded)) {
                return false;
            }
        }
        return true;
    }

    /** 启动时抓取的父进程启动时间；null 表示当时就读不到（无法做 pid 复用校验）。 */
    Long parentStartTime() {
        return recordedParentStartTime;
    }

    /** 是否按 {@code /proc} 探测（仅 Linux）；否则走 {@link ProcessHandle}。 */
    static boolean hasProc() {
        return USE_PROC;
    }

    /**
     * 父进程是否存在。读不到探测手段时一律当存在（无法判定时保守，绝不误退正在服务的进程）。
     *
     * <p>{@code pid<=0} 视为存在：没有有效父 pid 时守卫本就不激活，这里只是兜底。
     */
    static boolean parentPidExists(long pid) {
        if (pid <= 0) {
            return true; // 无法判定时保守视为存活，绝不误退正在服务的进程
        }
        if (hasProc()) {
            return Files.exists(Path.of("/proc", Long.toString(pid)));
        }
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    /**
     * 读取某 pid 的进程启动时间，用于识破 pid 被复用。读不到返回 null。
     *
     * <p>Linux 读内核 starttime（{@code /proc/<pid>/stat} 第 22 字段）；其他平台取
     * {@link ProcessHandle} 的启动时刻（epoch 毫秒）。两个口径各自内部一致即可——它只与
     * 本进程启动时记下的同一个 pid 的值比较，不跨平台比较。
     */
    static Long startTimeOf(long pid) {
        if (!hasProc()) {
            return processHandleStartTime(pid);
        }
        String[] fields = statFields(pid);
        if (fields == null || fields.length <= 19) {
            return null;
        }
        try {
            return Long.parseLong(fields[19]);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** {@link ProcessHandle} 口径的启动时间（epoch 毫秒）；进程不存在或读不到返回 null。 */
    private static Long processHandleStartTime(long pid) {
        if (pid <= 0) {
            return null;
        }
        return ProcessHandle.of(pid)
                .flatMap(h -> h.info().startInstant())
                .map(i -> i.toEpochMilli())
                .orElse(null);
    }

    /** pid 是否为僵尸（state=Z）——进程已死但尚未被父进程回收。无法判定按 false。 */
    static boolean isZombie(long pid) {
        if (!hasProc()) {
            return false; // 无 /proc 的平台没有可读的进程状态；已退出的进程在存活探测那里就会暴露
        }
        String[] fields = statFields(pid);
        return fields != null && fields.length > 0 && "Z".equals(fields[0]);
    }

    /**
     * 把 {@code /proc/<pid>/stat} 切成字段数组，首个元素是 state。读不到返回 null。
     *
     * <p>comm 字段可能含空格与括号，故从最后一个 {@code ')'} 之后切分：此后 state 为第 0 个字段。
     */
    private static String[] statFields(long pid) {
        if (pid <= 0) {
            return null;
        }
        try {
            String stat = Files.readString(Path.of("/proc", Long.toString(pid), "stat"));
            int after = stat.lastIndexOf(')');
            if (after < 0 || after + 1 >= stat.length()) {
                return null;
            }
            return stat.substring(after + 1).trim().split("\\s+");
        } catch (IOException e) {
            return null;
        }
    }

    /** 自退出钩子：单测覆盖为不真退，生产走 System.exit 触发 shutdown hook。 */
    void exitNow() {
        System.exit(0);
    }
}
