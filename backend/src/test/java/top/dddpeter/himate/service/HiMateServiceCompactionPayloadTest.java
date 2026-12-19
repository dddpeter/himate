package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;
import top.dddpeter.himate.memory.AutoCompactingChatMemory.CompactionEvent;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 压缩进度 notice 载荷：旧展示字段之外，触发口径字段（水位/窗口/原因）必须齐全透传，
 * 前端靠它们把「为什么压缩」讲完整。
 */
class HiMateServiceCompactionPayloadTest {

    @Test
    void compacted载荷带全触发口径字段() {
        CompactionEvent event = new CompactionEvent("compacted", 120, 47700, 64, 23000, 98,
                47700, 131072L, 0L, "token-line");
        Map<String, Object> payload = HiMateService.compactionPayload(event);
        assertEquals("compacted", payload.get("type"));
        assertEquals(120, payload.get("messageCount"));
        assertEquals(47700, payload.get("estTokens"));
        assertEquals(64, payload.get("keptCount"));
        assertEquals(23000, payload.get("estTokensAfter"));
        assertEquals(98, payload.get("checkpointSeq"));
        assertEquals(47700, payload.get("incrementTokens"));
        assertEquals(131072L, payload.get("contextWindow"));
        assertEquals(0L, payload.get("gateTokens"));
        assertEquals("token-line", payload.get("reason"));
    }

    @Test
    void degraded与failed载荷口径字段为零值与null() {
        CompactionEvent degraded = new CompactionEvent("degraded", 50, 9000, 48, 6000, 3,
                0, 0L, 0L, null);
        Map<String, Object> payload = HiMateService.compactionPayload(degraded);
        assertEquals("degraded", payload.get("type"));
        assertEquals(0, payload.get("incrementTokens"));
        // 复评 M4：事件未带窗口时下发兜底窗口，前端分母不再时有时无
        assertEquals(256000L, payload.get("contextWindow"));
        assertEquals(0L, payload.get("gateTokens"));
        assertNull(payload.get("reason"));

        CompactionEvent failed = new CompactionEvent("compaction_failed", 30, 8000, 0, 0, 0,
                0, 131072L, 0L, null);
        Map<String, Object> failedPayload = HiMateService.compactionPayload(failed);
        assertEquals("compaction_failed", failedPayload.get("type"));
        assertEquals(131072L, failedPayload.get("contextWindow"));
        assertEquals(0L, failedPayload.get("gateTokens"));
        assertNull(failedPayload.get("reason"));
    }
}
