package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 停止状态后端权威（2026-12-06 16:14 事故）：用户点停止后，另开浏览器标签/多窗口
 * 等没有前端叫停记录的客户端，凭 activeStreams 3s 轮询把余热幽灵流重新接回聊天窗——
 * 「转眼聊天又自己继续了」。修复后：cancelStream 打 userStopped 标记，
 * activeStreams 不再列出、join 一律拒绝（completeAll 的 closed 兜底）。
 */
class StreamHubStopTest {

    @Test
    void 停止标记语义() {
        StreamHub hub = new StreamHub(new SseEmitter(), "消息", null, null, "");
        assertFalse(hub.isUserStopped(), "新流未叫停");
        hub.markUserStopped();
        assertTrue(hub.isUserStopped(), "叫停后标记为真");
    }

    @Test
    void 已停止的流拒绝观看接入() {
        StreamHub hub = new StreamHub(new SseEmitter(), "消息", null, null, "");
        hub.markUserStopped();
        hub.completeAll();
        assertFalse(hub.join(new SseEmitter()), "停止后的 join 必须被拒（观看窗口不得复活余热流）");
    }

    @Test
    void 活跃流列表不列出已停止的会话() {
        Map<String, HiMateService.RuntimeEntry> streams = new LinkedHashMap<>();
        streams.put("sess-live", new HiMateService.RuntimeEntry("", "chat", 1, "进行中"));
        HiMateService.RuntimeEntry stopped = new HiMateService.RuntimeEntry("", "media", 1, "已叫停");
        stopped.stoppedAtStamp();
        streams.put("sess-stopped", stopped);
        List<Map<String, Object>> payloads = HiMateService.runtimeStreamPayloads(streams, false);
        assertEquals(1, payloads.size(), "已停止的流必须从活跃列表摘除");
        assertEquals("sess-live", payloads.get(0).get("sessionId"));
        assertEquals("chat", payloads.get(0).get("kind"), "载荷带 kind（前端身份/媒体回合 busy 判定依据）");
    }

    @Test
    void includeStopped时已停止的流带标记列出() {
        Map<String, HiMateService.RuntimeEntry> streams = new LinkedHashMap<>();
        streams.put("sess-live", new HiMateService.RuntimeEntry("owner-1", "chat", 1, "进行中"));
        HiMateService.RuntimeEntry stopped = new HiMateService.RuntimeEntry("owner-2", "media", 1, "已叫停");
        stopped.stoppedAtStamp();
        streams.put("sess-stopped", stopped);
        List<Map<String, Object>> payloads = HiMateService.runtimeStreamPayloads(streams, true);
        assertEquals(2, payloads.size(), "排队重发轮询需要看到余热流还在收尾");
        Map<String, Object> stoppedItem = payloads.stream()
                .filter(p -> "sess-stopped".equals(p.get("sessionId")))
                .findFirst().orElseThrow();
        assertEquals(Boolean.TRUE, stoppedItem.get("stopped"), "余热条目必须带 stopped 标记");
        Map<String, Object> liveItem = payloads.stream()
                .filter(p -> "sess-live".equals(p.get("sessionId")))
                .findFirst().orElseThrow();
        assertFalse(liveItem.containsKey("stopped"), "正常流不带 stopped 标记");
        assertEquals("owner-1", liveItem.get("ownerId"), "载荷带 ownerId（前端身份渲染依据）");
    }

    @Test
    void 媒体回合与chat流同表列出() {
        Map<String, HiMateService.RuntimeEntry> streams = new LinkedHashMap<>();
        streams.put("sess-media", new HiMateService.RuntimeEntry("owner-m", "media", 1, "画一张图"));
        List<Map<String, Object>> payloads = HiMateService.runtimeStreamPayloads(streams, false);
        assertEquals(1, payloads.size(), "媒体回合必须出现在活跃列表（R6.1 目标：观看端不再错显已处理）");
        assertEquals("sess-media", payloads.get(0).get("sessionId"));
        assertEquals("media", payloads.get(0).get("kind"));
    }

    @Test
    void 叫停戳幂等防并发收割() {
        HiMateService.RuntimeEntry entry = new HiMateService.RuntimeEntry("", "chat", 1, "消息");
        assertTrue(entry.stoppedAtStamp(), "首次置位成功");
        assertFalse(entry.stoppedAtStamp(), "重复置位返回 false（并发收割/取消防重）");
        assertTrue(entry.userStopped());
    }
}
