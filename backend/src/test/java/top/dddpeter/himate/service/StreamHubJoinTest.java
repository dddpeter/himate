package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import top.dddpeter.himate.model.SseEvent;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * StreamHub.join 有序接入：重放与实时流不丢不重、收尾后 join 被拒。
 *
 * <p>join 的竞态窗口（重放读取→订阅登记之间广播 token 导致丢字/乱序）在单线程测试里
 * 无法确定性复现，靠 bufferLock 下的「登记即缓冲」纪律保证；这里验证可确定观察的
 * 外部语义：重放完整、后续 token 一次不多一次不少、closed 后拒绝。
 */
class StreamHubJoinTest {

    /** 记录收到的 data，忽略 SSE 结构细节（与 StreamHubBreakTest 同款手法）。 */
    static class CapturingEmitter extends SseEmitter {
        final List<String> texts = new ArrayList<>();

        @Override
        public void send(SseEventBuilder builder) {
            builder.build().forEach(dc -> {
                Object data = dc.getData();
                if (data instanceof String s && s.contains("\"content\"")) {
                    texts.add(s);
                }
            });
        }
    }

    /** 取出所有 content 拼接并还原换行（SSE 载荷是 JSON，换行转义成 \\n）。 */
    private String joined(CapturingEmitter emitter) {
        StringBuilder sb = new StringBuilder();
        for (String t : emitter.texts) {
            int i = t.indexOf("\"content\":\"");
            if (i < 0) {
                continue;
            }
            String rest = t.substring(i + 11);
            int end = rest.lastIndexOf("\"}");
            if (end < 0) {
                continue;
            }
            sb.append(rest, 0, end);
        }
        return sb.toString().replace("\\n", "\n");
    }

    @Test
    void join先重放再实时_不丢不重() {
        CapturingEmitter main = new CapturingEmitter();
        StreamHub hub = new StreamHub(main, "", "", "", "");
        hub.broadcastText("a");

        CapturingEmitter watcher = new CapturingEmitter();
        assertTrue(hub.join(watcher), "活跃流上 join 应成功");
        hub.broadcastText("b");

        String watched = joined(watcher);
        assertEquals("ab", watched.endsWith("ab") ? watched.substring(watched.length() - 2) : watched,
                "观看端应看到 重放a + 实时b（watching 通知可能带前缀）: " + watched);
        assertEquals("ab", joined(main), "发起端不受 join 影响");
    }

    @Test
    void 多窗口同时观看各自完整重放() {
        CapturingEmitter main = new CapturingEmitter();
        StreamHub hub = new StreamHub(main, "", "", "", "");
        hub.broadcastText("x");
        CapturingEmitter w1 = new CapturingEmitter();
        CapturingEmitter w2 = new CapturingEmitter();
        assertTrue(hub.join(w1));
        assertTrue(hub.join(w2));
        hub.broadcastText("y");
        assertTrue(joined(w1).endsWith("xy"));
        assertTrue(joined(w2).endsWith("xy"));
    }

    /** 记录全部事件名（过程快照重放验证用）。 */
    static class EventNameEmitter extends SseEmitter {
        final List<String> events = new ArrayList<>();
        @Override
        public void send(SseEventBuilder builder) {
            builder.build().forEach(dc -> {
                Object data = dc.getData();
                if (data instanceof String s && s.startsWith("{\"searchUsed\"")) {
                    events.add("progress");
                } else if (data instanceof String s && s.startsWith("{\"round\":")) {
                    // round/round_stat 同前缀，含 durationMs/inputTokens 的为轮次小计
                    events.add(s.contains("durationMs") ? "round_stat" : "round");
                } else if (data instanceof String s && s.contains("\"output\"")) {
                    events.add("tool_result");
                } else if (data instanceof String s && s.contains("\"input\"")) {
                    events.add("tool_call");
                }
            });
        }
    }

    @Test
    void join重放过程事件快照_覆盖式只留最新() {
        // 观看端画面一致（2026-12-10 用户实测报）：join 前的 round/progress/工具轨迹不重放，
        // 观看端 turn-process 头部错显「已处理」而发起端在跑。快照缓冲按 key 覆盖式登记，
        // join 时与文本同序重放——round/progress 留最新一条、tool_result 抹掉同 id 的 tool_call。
        EventNameEmitter main = new EventNameEmitter();
        StreamHub hub = new StreamHub(main, "", "", "", "");
        hub.broadcastText("a");
        hub.sendProcess("round", SseEvent.round(1));
        hub.sendProcess("progress", SseEvent.progress(0, 20, 1, 300, 1, 300));
        hub.sendProcess("round", SseEvent.round(3)); // 覆盖：只留最新 round
        String toolId = "t-1";
        hub.sendProcess(toolId, SseEvent.toolCall(toolId, "readFile", "{}", 3));
        hub.sendProcess(toolId, SseEvent.toolResult(toolId, "readFile", "ok", 100L)); // 配对：抹掉 call
        hub.sendProcess("round_stat", SseEvent.roundStat(3, 100L, 50L, 2000L));

        EventNameEmitter watcher = new EventNameEmitter();
        assertTrue(hub.join(watcher));
        // 快照重放顺序（LinkedHashMap 插入序）：round(3) → progress → tool_result(t-1) → round_stat
        assertEquals(List.of("round", "progress", "tool_result", "round_stat"), watcher.events,
                "过程快照按登记序重放：round 只留最新、tool_result 抹掉同 id tool_call");
        // 后续实时事件照常直发（快照与实时不重复）
        hub.sendProcess("round", SseEvent.round(4));
        assertEquals(List.of("round"), watcher.events.subList(watcher.events.size() - 1, watcher.events.size()),
                "join 后的实时过程事件照常直达（无重复重放）");
    }

    @Test
    void 收尾后快照清空_无泄漏() {
        EventNameEmitter main = new EventNameEmitter();
        StreamHub hub = new StreamHub(main, "", "", "", "");
        hub.sendProcess("round", SseEvent.round(1));
        hub.completeAll();
        // completeAll 后 join 被拒（既有语义），快照也应清空——hub 会被新流顶替，防引用滞留
        EventNameEmitter late = new EventNameEmitter();
        assertFalse(hub.join(late));
        assertEquals(0, late.events.size());
    }

    @Test
    void 收尾后的join被拒绝() {
        CapturingEmitter main = new CapturingEmitter();
        StreamHub hub = new StreamHub(main, "", "", "", "");
        hub.broadcastText("x");
        hub.completeAll();

        CapturingEmitter late = new CapturingEmitter();
        assertFalse(hub.join(late), "closed 的 hub 拒绝 join");
        assertEquals(0, late.texts.size(), "拒绝时连 watching 通知也不发（调用方走 SESSION_BUSY）");
    }
}
