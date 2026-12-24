package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 主题标签清洗（PLAN-TOPIC-TIMELINE）：剥思考块/前缀/引号/句末标点、取首行、长度钳制。
 * 这些是「LLM 输出跑偏」的兜底——清洗失效会让时间轴上出现一整段提示词回显。
 */
class TopicDriftServiceTest {

    @Test
    void 剥掉漂移前缀() {
        assertEquals("重构主题轨迹", TopicDriftService.sanitizeLabel("漂移：重构主题轨迹"));
        assertEquals("重构主题轨迹", TopicDriftService.sanitizeLabel("漂移: 重构主题轨迹"));
        assertEquals("重构主题轨迹", TopicDriftService.sanitizeLabel("漂移：重构主题轨迹"));
    }

    @Test
    void 剥掉延续前缀() {
        assertEquals("主题A", TopicDriftService.sanitizeLabel("延续：主题A"));
    }

    @Test
    void 剥引号与句末标点() {
        assertEquals("主题排查", TopicDriftService.sanitizeLabel("“主题排查”。"));
        assertEquals("主题排查", TopicDriftService.sanitizeLabel("\"主题排查\""));
        assertEquals("主题排查", TopicDriftService.sanitizeLabel("《主题排查》！"));
    }

    @Test
    void 只取首行() {
        assertEquals("主题排查", TopicDriftService.sanitizeLabel("主题排查\n这是解释，不该出现"));
    }

    @Test
    void 剥内联思考块() {
        String raw = "<think>用户先问A再问B，看起来换题了</think>漂移：主题B";
        assertEquals("主题B", TopicDriftService.sanitizeLabel(raw), "思考块不得泄漏到标签里");
    }

    @Test
    void 未闭合思考块取前缀() {
        assertEquals("", TopicDriftService.sanitizeLabel("<think 还没想完"));
        assertEquals("主题A", TopicDriftService.sanitizeLabel("主题A<think 未闭合"));
    }

    @Test
    void 超长标签被钳制() {
        String longLabel = "这是一个非常非常长的主题名称用来验证长度钳制逻辑是否生效且不溢出";
        String out = TopicDriftService.sanitizeLabel(longLabel);
        assertTrue(out.length() <= top.dddpeter.himate.db.SessionTopicStore.MAX_LABEL_LEN,
                "标签长度必须钳制，实际=" + out.length());
    }

    @Test
    void 空输入安全() {
        assertEquals("", TopicDriftService.sanitizeLabel(null));
        assertEquals("", TopicDriftService.sanitizeLabel(""));
        assertEquals("", TopicDriftService.sanitizeLabel("   "));
    }
}
