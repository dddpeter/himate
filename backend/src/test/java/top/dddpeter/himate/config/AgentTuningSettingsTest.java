package top.dddpeter.himate.config;

import org.junit.jupiter.api.Test;
import top.dddpeter.himate.db.SessionMetaStore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 推理强度档位校验（41ef73d 评审补测）：
 * 非法档位必须入口拒绝（ IllegalArgumentException），空串=清除回退默认，合法档位 db 持久化。
 * 另覆盖全局默认推理强度的出厂兜底口径：db 无记录→low，显式清除（空串记录）→不设置，db 档位归一。
 */
class AgentTuningSettingsTest {

    private AgentTuningSettings newSettings(SessionMetaStore store) {
        return new AgentTuningSettings(store, 0.5, 0.2, 0.2, 0.0, 8, 200, 300, true);
    }

    @Test
    void 非法档位入口拒绝() {
        AgentTuningSettings s = newSettings(mock(SessionMetaStore.class));
        assertThrows(IllegalArgumentException.class, () -> s.saveClassifyReasoningEffort("ultra"));
        assertThrows(IllegalArgumentException.class, () -> s.saveClassifyReasoningEffort("highx"));
    }

    @Test
    void 档位大小写宽容归一() {
        // isAllowed trim+小写匹配：前后空白/大写输入不抛（容错契约）
        AgentTuningSettings s = newSettings(mock(SessionMetaStore.class));
        s.saveClassifyReasoningEffort(" HIGH ");
        assertEquals("high", s.classifyReasoningEffortOrEmpty());
    }

    @Test
    void 空串清除回退默认() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        AgentTuningSettings s = newSettings(store);
        s.saveClassifyReasoningEffort("none");
        s.saveClassifyReasoningEffort("");
        assertEquals("", s.classifyReasoningEffortOrEmpty());
        verify(store).putConfig("agent.classify.reasoning-effort", "");
    }

    @Test
    void 合法档位持久化并可读回() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        AgentTuningSettings s = newSettings(store);
        s.saveClassifyReasoningEffort("low");
        assertEquals("low", s.classifyReasoningEffortOrEmpty());
        verify(store).putConfig("agent.classify.reasoning-effort", "low");
        // null 视同清除
        s.saveClassifyReasoningEffort(null);
        assertEquals("", s.classifyReasoningEffortOrEmpty());
    }

    @Test
    void 默认强度出厂兜底low() {
        // mock 未 stub getConfig → 返回 null = db 无记录（全新实例）→ 出厂兜底 low
        AgentTuningSettings s = newSettings(mock(SessionMetaStore.class));
        assertEquals("low", s.defaultReasoningEffortOrEmpty());
    }

    @Test
    void 默认强度显式清除不回落出厂值() {
        // db 空串记录 = 用户显式清除 → 不设置走上游默认，不被出厂兜底覆盖
        SessionMetaStore store = mock(SessionMetaStore.class);
        when(store.getConfig(AgentTuningSettings.KEY_DEFAULT_REASONING_EFFORT)).thenReturn("");
        AgentTuningSettings s = newSettings(store);
        assertEquals("", s.defaultReasoningEffortOrEmpty());
    }

    @Test
    void 默认强度db档位大小写归一() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        when(store.getConfig(AgentTuningSettings.KEY_DEFAULT_REASONING_EFFORT)).thenReturn(" HIGH ");
        AgentTuningSettings s = newSettings(store);
        assertEquals("high", s.defaultReasoningEffortOrEmpty());
    }

    @Test
    void 默认强度运行时清除不回落出厂值() {
        // 运行期保存空串 = 显式清除；重启后 db 仍是空串记录，同样不会被出厂兜底覆盖
        AgentTuningSettings s = newSettings(mock(SessionMetaStore.class));
        s.saveDefaultReasoningEffort("");
        assertEquals("", s.defaultReasoningEffortOrEmpty());
    }

    @Test
    void 采样惩罚未设置时不透传且保存生效() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        AgentTuningSettings s = newSettings(store);
        // 出厂无记录 → null 不透传，走上游默认
        org.junit.jupiter.api.Assertions.assertNull(s.frequencyPenaltyOrNull());
        org.junit.jupiter.api.Assertions.assertNull(s.presencePenaltyOrNull());
        s.saveSamplingPenalty("frequency", 0.5);
        s.saveSamplingPenalty("presence", -0.2);
        org.junit.jupiter.api.Assertions.assertEquals(0.5, s.frequencyPenaltyOrNull());
        org.junit.jupiter.api.Assertions.assertEquals(-0.2, s.presencePenaltyOrNull());
        verify(store).putConfig(AgentTuningSettings.KEY_SAMPLING_FREQUENCY, "0.5");
        verify(store).putConfig(AgentTuningSettings.KEY_SAMPLING_PRESENCE, "-0.2");
    }

    @Test
    void 采样惩罚越界拒绝且清除落空串() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        AgentTuningSettings s = newSettings(store);
        s.saveSamplingPenalty("frequency", 0.5);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> s.saveSamplingPenalty("frequency", 2.5));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> s.saveSamplingPenalty("presence", -2.1));
        s.saveSamplingPenalty("frequency", null);
        org.junit.jupiter.api.Assertions.assertNull(s.frequencyPenaltyOrNull());
        org.junit.jupiter.api.Assertions.assertFalse(s.dbSamplingPenaltySet("frequency"));
        // 显式清除落空串记录（重启后不会被兜底覆盖）
        verify(store).putConfig(AgentTuningSettings.KEY_SAMPLING_FREQUENCY, "");
    }

    @Test
    void 采样惩罚db记录启动即生效且越界记录忽略() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        when(store.getConfig(AgentTuningSettings.KEY_SAMPLING_FREQUENCY)).thenReturn("1.0");
        when(store.getConfig(AgentTuningSettings.KEY_SAMPLING_PRESENCE)).thenReturn("9.9");
        AgentTuningSettings s = newSettings(store);
        org.junit.jupiter.api.Assertions.assertEquals(1.0, s.frequencyPenaltyOrNull());
        // db 越界记录（手改库）视为未设置
        org.junit.jupiter.api.Assertions.assertNull(s.presencePenaltyOrNull());
    }

    @Test
    void 完成闸门默认开启且续跑上限默认五段() {
        AgentTuningSettings defaults = newSettings(mock(SessionMetaStore.class));
        assertTrue(defaults.planCompletionGateEnabled());
        assertEquals(AgentTuningSettings.DEFAULT_PLAN_GATE_MAX_CONTINUATIONS, defaults.planGateMaxContinuations());
    }

    @Test
    void 完成闸门db覆盖生效且越界记录忽略() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        when(store.getConfig(AgentTuningSettings.KEY_PLAN_COMPLETION_GATE)).thenReturn("false");
        when(store.getConfig(AgentTuningSettings.KEY_PLAN_GATE_MAX_CONTINUATIONS)).thenReturn("0");
        AgentTuningSettings s = newSettings(store);
        assertFalse(s.planCompletionGateEnabled());
        assertEquals(0, s.planGateMaxContinuations(), "0 = 只提示不续跑");

        SessionMetaStore outOfRange = mock(SessionMetaStore.class);
        when(outOfRange.getConfig(AgentTuningSettings.KEY_PLAN_GATE_MAX_CONTINUATIONS)).thenReturn("99");
        assertEquals(5, newSettings(outOfRange).planGateMaxContinuations(), "越界记录（手改库）视为未设置");
    }

    @Test
    void 清单进行中上限默认四条且db覆盖生效() {
        assertEquals(4, newSettings(mock(SessionMetaStore.class)).todoMaxInProgress());
        SessionMetaStore store = mock(SessionMetaStore.class);
        when(store.getConfig(AgentTuningSettings.KEY_TODO_MAX_IN_PROGRESS)).thenReturn("2");
        assertEquals(2, newSettings(store).todoMaxInProgress());
        SessionMetaStore zero = mock(SessionMetaStore.class);
        when(zero.getConfig(AgentTuningSettings.KEY_TODO_MAX_IN_PROGRESS)).thenReturn("0");
        assertEquals(4, newSettings(zero).todoMaxInProgress(), "越界记录（手改库）视为未设置");
    }

    @Test
    void 瞬态重试次数与退避封顶默认值及db覆盖() {
        AgentTuningSettings defaults = newSettings(mock(SessionMetaStore.class));
        assertEquals(4, defaults.llmTransientRetries());
        assertEquals(30_000L, defaults.llmBackoffMaxMs());

        SessionMetaStore store = mock(SessionMetaStore.class);
        when(store.getConfig(AgentTuningSettings.KEY_LLM_TRANSIENT_RETRIES)).thenReturn("0");
        when(store.getConfig(AgentTuningSettings.KEY_LLM_BACKOFF_MAX_MS)).thenReturn("5000");
        AgentTuningSettings s = newSettings(store);
        assertEquals(0, s.llmTransientRetries(), "0 = 不在步骤内重试");
        assertEquals(5_000L, s.llmBackoffMaxMs());

        SessionMetaStore outOfRange = mock(SessionMetaStore.class);
        when(outOfRange.getConfig(AgentTuningSettings.KEY_LLM_TRANSIENT_RETRIES)).thenReturn("99");
        when(outOfRange.getConfig(AgentTuningSettings.KEY_LLM_BACKOFF_MAX_MS)).thenReturn("10");
        assertEquals(4, newSettings(outOfRange).llmTransientRetries(), "越界记录（手改库）视为未设置");
        assertEquals(30_000L, newSettings(outOfRange).llmBackoffMaxMs());
    }
}
