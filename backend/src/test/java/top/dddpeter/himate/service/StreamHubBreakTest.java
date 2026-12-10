package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * StreamHub.ensureParagraphBreak：多轮工具调用旁白的段落分隔。
 *
 * <p>用可捕获事件的 fake emitter 观察实际广播出的文本，断言不重复补空行。
 */
class StreamHubBreakTest {

    /** 记录收到的 data，忽略 SSE 结构细节。 */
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

    /** 取出所有 content 拼接；SSE 载荷是 JSON，换行被转义成反斜杠+n，这里还原成真实换行。 */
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

    private static final String NL = "\n";

    @Test
    void 无文本时不补分隔() {
        CapturingEmitter em = new CapturingEmitter();
        StreamHub hub = new StreamHub(em, "u", "uid", "aid", "");
        hub.ensureParagraphBreak();
        assertEquals(0, em.texts.size());
    }

    @Test
    void 末尾非换行时补空行() {
        CapturingEmitter em = new CapturingEmitter();
        StreamHub hub = new StreamHub(em, "u", "uid", "aid", "");
        hub.broadcastText("第一轮旁白：");
        hub.ensureParagraphBreak();
        assertEquals("第一轮旁白：" + NL + NL, joined(em));
    }

    @Test
    void 末尾单换行补成空行() {
        CapturingEmitter em = new CapturingEmitter();
        StreamHub hub = new StreamHub(em, "u", "uid", "aid", "");
        hub.broadcastText("旁白：" + NL);
        hub.ensureParagraphBreak();
        assertEquals("旁白：" + NL + NL, joined(em));
    }

    @Test
    void 已有空行时不重复补() {
        CapturingEmitter em = new CapturingEmitter();
        StreamHub hub = new StreamHub(em, "u", "uid", "aid", "");
        hub.broadcastText("旁白：" + NL + NL);
        hub.ensureParagraphBreak();
        hub.ensureParagraphBreak();
        assertEquals("旁白：" + NL + NL, joined(em));
    }

    @Test
    void 后接入窗口重放已积累文本() {
        CapturingEmitter main = new CapturingEmitter();
        StreamHub hub = new StreamHub(main, "u", "uid", "aid", "");
        hub.broadcastText("第一段");
        hub.broadcastText("第二段");

        CapturingEmitter watcher = new CapturingEmitter();
        hub.join(watcher);
        assertEquals("第一段第二段", joined(watcher));

        // 接入后的实时 token 继续到达，重放缓冲与实时流一致
        hub.broadcastText("第三段");
        assertEquals("第一段第二段第三段", joined(watcher));
    }
}