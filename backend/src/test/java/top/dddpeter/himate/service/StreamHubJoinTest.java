package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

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
