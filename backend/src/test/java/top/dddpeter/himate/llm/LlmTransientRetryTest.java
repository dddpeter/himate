package top.dddpeter.himate.llm;

import org.junit.jupiter.api.Test;
import top.dddpeter.himate.config.AgentTuningSettings;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 瞬态重试策略（PLAN-AUTO-PLAN-EXECUTE T6）：指数退避的序列与封顶、抖动范围、
 * 次数/封顶读设置项，以及重试事件的按会话挂摘。
 */
class LlmTransientRetryTest {

    @Test
    void 退避按指数增长并在封顶处停住() {
        assertEquals(500L, LlmTransientRetry.backoffMs(1, 30_000L, 0.5), "抖动中值即基准值");
        assertEquals(1_000L, LlmTransientRetry.backoffMs(2, 30_000L, 0.5));
        assertEquals(2_000L, LlmTransientRetry.backoffMs(3, 30_000L, 0.5));
        assertEquals(4_000L, LlmTransientRetry.backoffMs(4, 30_000L, 0.5));
        assertEquals(30_000L, LlmTransientRetry.backoffMs(7, 30_000L, 0.5), "32000 封到 30000");
        assertEquals(30_000L, LlmTransientRetry.backoffMs(40, 30_000L, 0.5), "再往后不再增长");
        assertEquals(2_000L, LlmTransientRetry.backoffMs(5, 2_000L, 0.5), "封顶可调低");
    }

    @Test
    void 抖动在正负一成内且不越过封顶() {
        assertEquals(450L, LlmTransientRetry.backoffMs(1, 30_000L, 0.0));
        assertEquals(550L, LlmTransientRetry.backoffMs(1, 30_000L, 0.999999));
        assertEquals(30_000L, LlmTransientRetry.backoffMs(7, 30_000L, 0.999999), "封顶处抖动后仍不超封顶");
        for (int attempt = 1; attempt <= 6; attempt++) {
            long base = Math.min(500L << (attempt - 1), 30_000L);
            for (double random : new double[]{0.0, 0.25, 0.5, 0.75, 0.999999}) {
                long actual = LlmTransientRetry.backoffMs(attempt, 30_000L, random);
                assertTrue(actual >= Math.round(base * 0.9) && actual <= Math.min(30_000L, Math.round(base * 1.1)),
                        "attempt=" + attempt + " random=" + random + " actual=" + actual);
            }
        }
    }

    @Test
    void 非法入参不炸() {
        assertEquals(450L, LlmTransientRetry.backoffMs(0, 30_000L, 0.0), "序号从 1 起");
        assertEquals(1L, LlmTransientRetry.backoffMs(3, 0L, 0.5), "封顶为 0 时至少等 1ms");
        assertEquals(550L, LlmTransientRetry.backoffMs(1, 30_000L, 5.0), "越界随机数按上界处理");
        assertEquals(450L, LlmTransientRetry.backoffMs(1, 30_000L, -1.0), "负随机数按下界处理");
    }

    @Test
    void 次数与封顶读设置项() {
        AgentTuningSettings tuning = mock(AgentTuningSettings.class);
        when(tuning.llmTransientRetries()).thenReturn(3);
        when(tuning.llmBackoffMaxMs()).thenReturn(8_000L);
        LlmTransientRetry retry = new LlmTransientRetry(tuning);
        assertEquals(3, retry.maxRetries());
        assertEquals(8_000L, retry.backoffMaxMs());

        LlmTransientRetry bare = new LlmTransientRetry(null);
        assertEquals(AgentTuningSettings.DEFAULT_LLM_TRANSIENT_RETRIES, bare.maxRetries());
        assertEquals(AgentTuningSettings.DEFAULT_LLM_BACKOFF_MAX_MS, bare.backoffMaxMs());
    }

    @Test
    void 重试事件只推给本会话的监听且摘除后静默() {
        LlmTransientRetry retry = new LlmTransientRetry(null);
        List<String> events = new ArrayList<>();
        retry.setListener("s1", (attempt, attemptsMax, backoffMs, code) ->
                events.add(attempt + "/" + attemptsMax + "/" + backoffMs + "/" + code));

        retry.fire("s1", 1, 4, 512L, "RATE_LIMIT");
        retry.fire("s2", 1, 4, 512L, "RATE_LIMIT");
        retry.fire(null, 1, 4, 512L, "RATE_LIMIT");
        assertEquals(List.of("1/4/512/RATE_LIMIT"), events, "别的会话与无会话上下文的调用不推");

        retry.setListener("s1", null);
        retry.fire("s1", 2, 4, 1000L, "RATE_LIMIT");
        assertEquals(1, events.size(), "摘除后不再推");
    }

    @Test
    void 监听抛异常不影响重试主流程() {
        LlmTransientRetry retry = new LlmTransientRetry(null);
        retry.setListener("s1", (attempt, attemptsMax, backoffMs, code) -> {
            throw new IllegalStateException("hub 已关闭");
        });
        retry.fire("s1", 1, 4, 512L, "SERVER");
    }
}
