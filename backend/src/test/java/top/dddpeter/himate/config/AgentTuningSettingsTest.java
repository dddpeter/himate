package top.dddpeter.himate.config;

import org.junit.jupiter.api.Test;
import top.dddpeter.himate.db.SessionMetaStore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * 意图分类器推理强度档位校验（41ef73d 评审补测）：
 * 非法档位必须入口拒绝（ IllegalArgumentException），空串=清除回退默认，合法档位 db 持久化。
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
}
