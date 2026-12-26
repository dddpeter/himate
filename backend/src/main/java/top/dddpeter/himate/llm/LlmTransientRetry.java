package top.dddpeter.himate.llm;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.config.AgentTuningSettings;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 流式请求的瞬态重试策略（PLAN-AUTO-PLAN-EXECUTE T6，吸收自 deepseek-harness 的 llm-retry）：
 * 指数退避封顶 + 对称抖动，次数与封顶来自设置项、运行时可调；并承载重试事件的按会话监听
 * （流式链路据此往聊天窗口推过程事件，让「卡住不动」的几秒有解释）。
 *
 * <p>策略对象是进程级单例而 {@link SelfHealingStreamingChatModel} 每个模型档案各一份，
 * 所以监听表放在这里。不提供无上限重试：鉴权失败、欠费这类永久性错误会一直重试且每次计费。
 */
@Component
public class LlmTransientRetry {

    private static final Logger log = LoggerFactory.getLogger(LlmTransientRetry.class);

    /** 退避基数（毫秒）：第 n 次重试的基准等待 = 基数 × 2^(n-1)，封顶前依次为 0.5/1/2/4 秒。 */
    public static final long BASE_BACKOFF_MS = 500L;

    /** 抖动幅度：实际等待在基准值 ±10% 内随机，错开同时失败的并发请求。 */
    static final double JITTER_RATIO = 0.1;

    /** 重试事件监听（按会话登记，流开工挂上、收尾摘除）。 */
    public interface Listener {
        void onRetry(int attempt, int attemptsMax, long backoffMs, String code);
    }

    private final AgentTuningSettings tuningSettings;
    private final ConcurrentHashMap<String, Listener> listeners = new ConcurrentHashMap<>();

    public LlmTransientRetry(AgentTuningSettings tuningSettings) {
        this.tuningSettings = tuningSettings;
    }

    /** 挂/摘某会话的重试监听；传 null 即摘除。 */
    public void setListener(String sessionId, Listener listener) {
        if (sessionId == null) {
            return;
        }
        if (listener == null) {
            listeners.remove(sessionId);
        } else {
            listeners.put(sessionId, listener);
        }
    }

    /** 瞬态故障原样重试次数（db 优先，默认 4）。 */
    public int maxRetries() {
        return tuningSettings == null ? AgentTuningSettings.DEFAULT_LLM_TRANSIENT_RETRIES
                : tuningSettings.llmTransientRetries();
    }

    /** 退避封顶毫秒数（db 优先，默认 30000）。 */
    public long backoffMaxMs() {
        return tuningSettings == null ? AgentTuningSettings.DEFAULT_LLM_BACKOFF_MAX_MS
                : tuningSettings.llmBackoffMaxMs();
    }

    /**
     * 第 attempt 次重试的等待时长（纯函数）：min(基数 × 2^(attempt-1), 封顶) 再加 ±10% 抖动，
     * 抖动后仍不超过封顶。
     *
     * @param attempt 重试序号，从 1 起
     * @param random  [0,1) 随机数（由调用方传入，便于单测钉边界）
     */
    public static long backoffMs(int attempt, long backoffMaxMs, double random) {
        long cap = Math.max(1L, backoffMaxMs);
        int shift = Math.min(Math.max(attempt, 1) - 1, 20);
        long base = Math.min(BASE_BACKOFF_MS << shift, cap);
        double jitter = (1.0 - JITTER_RATIO) + 2 * JITTER_RATIO * Math.min(Math.max(random, 0.0), 0.999999);
        return Math.max(1L, Math.min(cap, Math.round(base * jitter)));
    }

    /** 向该会话的监听推一次重试事件；无监听（子代理/无会话上下文）静默。 */
    public void fire(String sessionId, int attempt, int attemptsMax, long backoffMs, String code) {
        Listener listener = sessionId == null ? null : listeners.get(sessionId);
        if (listener == null) {
            return;
        }
        try {
            listener.onRetry(attempt, attemptsMax, backoffMs, code);
        } catch (Exception e) {
            log.warn("重试事件监听异常（忽略）: sessionId={} {}", sessionId, e.getMessage());
        }
    }
}
