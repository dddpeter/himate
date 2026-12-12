package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * watching 通知携带发起端附件清单（name/path/kind）：观看端据此重建与发起端同构的
 * 附件气泡（图片内联预览 + 文档卡），修复观看端只见文字不见附件（2026-12-12）。
 */
class StreamHubWatchingFilesTest {

    /** 只捕获 notice 事件的 data（与 StreamHubJoinTest.CapturingEmitter 同款手法）。 */
    static class NoticeCapturingEmitter extends SseEmitter {
        final List<String> notices = new ArrayList<>();

        @Override
        public void send(SseEventBuilder builder) {
            builder.build().forEach(dc -> {
                Object data = dc.getData();
                if (data instanceof String s && s.contains("\"watching\"")) {
                    notices.add(s);
                }
            });
        }
    }

    @Test
    void watching通知携带附件清单供观看端重建气泡() {
        NoticeCapturingEmitter main = new NoticeCapturingEmitter();
        List<Map<String, String>> files = List.of(
                Map.of("name", "a.png", "path", "p1.png", "kind", "image"),
                Map.of("name", "b.docx", "path", "p2.docx", "kind", "doc"));
        StreamHub hub = new StreamHub(main, "看图回答", "", "", "", files);

        NoticeCapturingEmitter watcher = new NoticeCapturingEmitter();
        assertTrue(hub.join(watcher), "活跃流上 join 应成功");
        assertFalse(watcher.notices.isEmpty(), "join 应先推 watching 通知");
        String notice = watcher.notices.get(0);
        assertTrue(notice.contains("\"userFiles\""), "通知应含 userFiles 字段: " + notice);
        assertTrue(notice.contains("a.png") && notice.contains("\"kind\":\"image\""),
                "图片附件 kind=image: " + notice);
        assertTrue(notice.contains("b.docx") && notice.contains("\"kind\":\"doc\""),
                "文档附件 kind=doc: " + notice);
        assertTrue(notice.contains("\"userMessage\":\"看图回答\""), "文字与附件同载: " + notice);
    }

    @Test
    void 无附件时userFiles为空数组() {
        NoticeCapturingEmitter main = new NoticeCapturingEmitter();
        // 5 参旧构造（兼容入口）：userFiles 缺省为空列表，字段始终存在
        StreamHub hub = new StreamHub(main, "纯文本", "", "", "");

        NoticeCapturingEmitter watcher = new NoticeCapturingEmitter();
        assertTrue(hub.join(watcher));
        assertFalse(watcher.notices.isEmpty());
        String notice = watcher.notices.get(0);
        assertTrue(notice.contains("\"userFiles\":[]"), "空附件应为空数组: " + notice);
    }
}
