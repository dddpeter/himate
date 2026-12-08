package top.dddpeter.himate.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 用户停止信号登记表（真停止语义：停即停，工具边界立即自杀）。
 *
 * <p>{@code cancelStream} 置位后，正在运行的 agent 循环在<b>下一个工具边界</b>感知并抛出
 * {@link UserStoppedException}——回合作废、锁即刻释放。正在流式输出的那一次 LLM 调用
 * 由 {@code LlmStreamCancellation} 经 HTTP 层 SSE parsingHandle 物理掐断（langchain4j
 * 1.18 模型层无取消句柄——{@code ResponseHandle} 构造后即弃、传给 handler 的
 * {@code StreamingHandle} 是 CancellationUnsupported 空实现；SSE 解析循环逐行检查
 * isCancelled，cancel() 即关流断连）。未归属到会话的调用（自愈重试在回调线程上直发等）
 * 剩余 token 流完即止（秒级）；真正的杀点在工具边界，因为工具执行占着 agent 循环线程，
 * 抛异常即杀死整个循环。
 *
 * <p>生命周期：{@code cancelStream} 置位 → 工具边界检查抛出 / 或自然收尾时
 * {@link #clear}（幂等，收尾兜底清除防泄漏）。新回合开工时若残留旧标记（上一轮停止
 * 后从未再进工具边界），由开工清理而非拒绝——标记只属于「当前正在跑的那个回合」。
 *
 * <p>不做超时自动清除：标记残留的最坏后果是下一回合的第一个工具被误杀一次（该回合
 * onError 会写 FAILED，用户重发即恢复）；由新回合开工时 {@link #clearIfFresh} 与
 * 自然收尾兜底清除共同收敛，删除会话时同样清理。
 */
@Component
public class StopSignalRegistry {

    private static final Logger log = LoggerFactory.getLogger(StopSignalRegistry.class);

    /** 置位时刻（毫秒）：判定「标记是否属于正在跑的回合」用——新回合开工时间晚于置位时刻，标记即过期。 */
    private final ConcurrentHashMap<String, Long> stoppedAt = new ConcurrentHashMap<>();

    /**
     * 用户停止：置位（记录时刻）。幂等；重复置位刷新时刻无副作用。
     */
    public void stop(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        stoppedAt.put(sessionId, System.currentTimeMillis());
        log.info("停止信号置位: sessionId={}", sessionId);
    }

    /** 是否已置位（工具边界检查用；不区分新旧回合，配合 {@link #startedAt} 使用）。 */
    public boolean isStopped(String sessionId) {
        return sessionId != null && stoppedAt.containsKey(sessionId);
    }

    /** 置位时刻；未置位返回 0。 */
    public long stoppedAtOf(String sessionId) {
        if (sessionId == null) {
            return 0L;
        }
        Long t = stoppedAt.get(sessionId);
        return t == null ? 0L : t;
    }

    /**
     * 新回合开工登记：开工时刻晚于停止标记置位时刻时，旧标记属于上一回合的残留
     * （停止后从未再进工具边界即已自然收尾），直接清除——不拒绝新回合。
     * 返回清除的标记数（0 或 1，测试用）。
     */
    public int clearIfFresh(String sessionId, long turnStartedAt) {
        if (sessionId == null) {
            return 0;
        }
        Long t = stoppedAt.get(sessionId);
        if (t != null && turnStartedAt >= t) {
            stoppedAt.remove(sessionId);
            return 1;
        }
        return 0;
    }

    /** 清除标记（收尾兜底/会话删除时调用，幂等）。 */
    public void clear(String sessionId) {
        if (sessionId != null) {
            stoppedAt.remove(sessionId);
        }
    }

    /** 当前置位中的会话数（监控/测试用）。 */
    public int size() {
        return stoppedAt.size();
    }

    /** 已置位的会话集合（收尾兜底遍历用）。 */
    public Set<String> sessions() {
        return Set.copyOf(stoppedAt.keySet());
    }
}
