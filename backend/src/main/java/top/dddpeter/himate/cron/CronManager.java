package top.dddpeter.himate.cron;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.CronJobStore;

import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 定时任务调度器（PLAN-CAPABILITY-UPGRADES 一）：单守护线程 ScheduledExecutor + SQLite 状态表
 * 的项目家法（不引 Quartz/APScheduler）。boot 时全量重建（幂等），运行期增删改走
 * {@link #reschedule}/{@link #cancel}，触发交给 {@link CronDelivery}。
 *
 * <p>错过策略（照抄 Octop）：循环任务 misfire 不补跑（等下一 tick，间隔式从当前时刻重排）；
 * 一次性任务错过后标 missed 并禁用。调度延迟容差 60s（misfire grace 的等价物：调度器本身
 * 只会对「计算出的下一时刻」负责，进程重启造成的错过走 missed 分支）。
 */
@Component
public class CronManager {

    private static final Logger log = LoggerFactory.getLogger(CronManager.class);

    private final CronJobStore jobStore;
    private final CronDelivery delivery;
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "cron-manager");
                t.setDaemon(true);
                return t;
            });
    /** job id → 已排队的 handle（重排时先取消旧的）。 */
    private final Map<String, ScheduledFuture<?>> handles = new ConcurrentHashMap<>();
    /** 投递专用线程池（评审 C3）：长 AGENT 投递不再独占调度线程，多任务不互饿；同会话互斥仍由 HiMateService 会话锁保证。 */
    private final ExecutorService deliveryPool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "cron-delivery");
        t.setDaemon(true);
        return t;
    });
    /** 在投中的任务（防重叠：投递耗时超过间隔时跳过本轮，由收尾统一重排）。 */
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    public CronManager(CronJobStore jobStore, CronDelivery delivery) {
        this.jobStore = jobStore;
        this.delivery = delivery;
        // boot 重建：构造期直接做（表在 DbConfig 已建好；SQLite 就绪顺序由 Spring 依赖保证）
        rebuildAll();
    }

    /** 全量重建调度（启动时；单任务改动走 reschedule，无需整体重建）。 */
    public synchronized void rebuildAll() {
        handles.values().forEach(f -> f.cancel(false));
        handles.clear();
        int scheduled = 0;
        for (CronJobStore.CronJob job : jobStore.listAll()) {
            if (job.enabled() && schedule(job)) {
                scheduled++;
            }
        }
        log.info("cron 任务调度重建: 共 {} 个启用任务", scheduled);
    }

    /**
     * 排一个任务的下一次触发；返回是否排上（禁用/一次性已过期/无法计算返回 false）。
     * 一次性过期（>24h 宽限判定太复杂，简化为：date 已过即 missed）标 missed 并禁用。
     */
    public synchronized boolean schedule(CronJobStore.CronJob job) {
        if (!job.enabled()) {
            return false;
        }
        CronSpec spec;
        try {
            spec = CronSpec.parse(job.scheduleSpec());
        } catch (IllegalArgumentException e) {
            log.warn("cron spec 非法，任务停用: job={} spec={} error={}", job.id(), job.scheduleSpec(), e.getMessage());
            jobStore.recordRun(job.id(), System.currentTimeMillis(), "error", "spec 非法：" + e.getMessage());
            jobStore.setEnabled(job.id(), false);
            return false;
        }
        Instant now = Instant.now();
        Instant next = spec.nextAfter(now);
        if (next == null) {
            // 一次性任务已过期：标 missed 并禁用（不补跑——「昨天 9 点的提醒」现在响是骚扰）
            jobStore.recordRun(job.id(), now.toEpochMilli(), "missed", "触发时刻已过，不再补跑");
            jobStore.setEnabled(job.id(), false);
            log.info("cron 一次性任务已过期标 missed: job={}", job.id());
            return false;
        }
        long delayMs = Math.max(0, next.toEpochMilli() - now.toEpochMilli());
        cancel(job.id());
        handles.put(job.id(), scheduler.schedule(() -> fire(job.id(), spec), delayMs, TimeUnit.MILLISECONDS));
        log.debug("cron 已排程: job={} next={}", job.id(), next);
        return true;
    }

    /** 触发：投递（专用线程池）→ 落结果 → 重排下一次（一次性任务跑完自动禁用，Octop 同款）。 */
    private void fire(String jobId, CronSpec spec) {
        CronJobStore.CronJob job = jobStore.findById(jobId);
        if (job == null || !job.enabled()) {
            return; // 期间被删/停
        }
        if (!inFlight.add(jobId)) {
            // 上一轮投递还没跑完（耗时超过触发间隔）：本轮跳过，收尾时统一重排，绝不并发双跑
            log.info("cron 任务上一轮仍在执行，跳过本轮触发: job={}", jobId);
            return;
        }
        long started = System.currentTimeMillis();
        deliveryPool.execute(() -> {
            // 出队后复核 job 行仍在（评审黄2）：投递池排队期间用户可能 deleteSession
            // 触发 cancelBySession 删行——此时直接放弃投递，防止 chat 的 ensureSession
            // 复活已删会话烧 token 写副本（R1 意图豁口）
            if (jobStore.findById(jobId) == null) {
                inFlight.remove(jobId);
                log.info("cron 任务在排队期间已被删除，放弃投递: job={}", jobId);
                return;
            }
            CronDelivery.Result result;
            try {
                result = delivery.deliver(job);
            } catch (Exception e) {
                // 投递内部应自捕，这里是最后防线：投递线程绝不能死
                result = new CronDelivery.Result(false, e.getClass().getSimpleName() + ": " + e.getMessage());
            }
            long durationMs = System.currentTimeMillis() - started;
            CronDelivery.Result finalResult = result;
            scheduler.execute(() -> finishFire(jobId, spec, started, durationMs, job.taskType(), finalResult));
        });
    }

    /** 投递收尾（调度线程）：落结果、重排、摘 inFlight 标记。 */
    private void finishFire(String jobId, CronSpec spec, long started, long durationMs,
                            String taskType, CronDelivery.Result result) {
        try {
            inFlight.remove(jobId);
            jobStore.recordRun(jobId, started, result.ok() ? "ok" : "error", result.error());
            if (result.ok()) {
                log.info("cron 任务已投递: job={} type={} 耗时={}ms", jobId, taskType, durationMs);
            } else {
                log.warn("cron 任务投递失败: job={} error={}", jobId, result.error());
            }
            if (spec.oneShot()) {
                jobStore.setEnabled(jobId, false);
                return;
            }
            CronJobStore.CronJob latest = jobStore.findById(jobId);
            if (latest != null && latest.enabled()) {
                schedule(latest);
            }
        } catch (Exception e) {
            inFlight.remove(jobId);
            log.warn("cron 投递收尾失败（已摘 inFlight 标记）: job={} error={}", jobId, e.getMessage());
            // 补偿重排（评审黄1）：循环任务 handle 已消费，收尾任何一步抛异常若不重排
            // 任务会静默停摆到重启。best-effort 再排一次，仍失败只能告警
            try {
                CronJobStore.CronJob latest = jobStore.findById(jobId);
                if (latest != null && latest.enabled()) {
                    schedule(latest);
                    log.info("cron 任务已补偿重排: job={}", jobId);
                }
            } catch (Exception ex) {
                log.error("cron 任务补偿重排也失败，任务停摆待人工介入: job={} error={}", jobId, ex.getMessage());
            }
        }
    }

    /** 单任务重排（创建/更新/启停后调用；禁用任务取消排队）。 */
    public synchronized void reschedule(String jobId) {
        CronJobStore.CronJob job = jobStore.findById(jobId);
        cancel(jobId);
        if (job != null && job.enabled()) {
            schedule(job);
        }
    }

    /** 取消某任务的排队（删除/停用/重排前）。 */
    public synchronized void cancel(String jobId) {
        ScheduledFuture<?> f = handles.remove(jobId);
        if (f != null) {
            f.cancel(false);
        }
    }

    /** 会话删除级联（评审 R1）：取消该会话全部任务的排队并删除任务行。 */
    public synchronized void cancelBySession(String sessionId) {
        for (CronJobStore.CronJob job : jobStore.listBySession(sessionId)) {
            cancel(job.id());
        }
        jobStore.deleteBySession(sessionId);
    }

    /** 立即手跑一次（不改变既有排程；结果照常落 last_status）。投递走独立线程不卡调用方。 */
    public void runNow(String jobId) {
        scheduler.execute(() -> {
            CronJobStore.CronJob job = jobStore.findById(jobId);
            if (job == null) {
                return;
            }
            CronSpec spec;
            try {
                spec = CronSpec.parse(job.scheduleSpec());
            } catch (IllegalArgumentException e) {
                jobStore.recordRun(jobId, System.currentTimeMillis(), "error", "spec 非法：" + e.getMessage());
                return;
            }
            fire(jobId, spec);
        });
    }

    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
        // 评审 P2-3：投递池一并关停，优雅停机时进行中的投递不依赖 daemon 兜底
        deliveryPool.shutdownNow();
    }
}
