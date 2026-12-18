package top.dddpeter.himate.a2a;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * A2A 孤儿任务看门狗（PLAN-A2A-V1 #17）：message/send 超时后任务停在 working，若底层流真死了
 * 没人再写终态，tasks/get 会永远返回假状态。
 *
 * <p>每 60s 扫一次非终态且 updated_at 超过阈值的任务，置 FAILED。用条件更新
 * （{@link A2aTaskStore#updateIfStale}）：若真实流在此期间写了终态，看门狗的更新落空——先到者为准。
 */
@Service
public class A2aTaskWatchdog {

    private static final Logger log = LoggerFactory.getLogger(A2aTaskWatchdog.class);

    private final A2aTaskStore taskStore;
    private final long orphanTimeoutSeconds;

    public A2aTaskWatchdog(A2aTaskStore taskStore,
                           @Value("${himate.a2a.orphan-timeout-seconds:900}") long orphanTimeoutSeconds) {
        this.taskStore = taskStore;
        this.orphanTimeoutSeconds = orphanTimeoutSeconds;
    }

    /** 扫一轮，返回置 failed 的任务数（单测直接调）。 */
    @Scheduled(fixedDelay = 60_000L, initialDelay = 60_000L)
    public int sweep() {
        long before = System.currentTimeMillis() - orphanTimeoutSeconds * 1000L;
        List<Map<String, Object>> stale = taskStore.findStaleNonTerminal(before);
        int n = 0;
        for (Map<String, Object> row : stale) {
            String id = String.valueOf(row.get("id"));
            long stamp = row.get("updated_at") instanceof Number num ? num.longValue() : 0L;
            if (taskStore.updateIfStale(id, JsonRpc.States.FAILED, null, "orphaned: no progress", stamp)) {
                n++;
                log.info("A2A 孤儿任务置 failed: taskId={}", id);
            }
        }
        return n;
    }
}
