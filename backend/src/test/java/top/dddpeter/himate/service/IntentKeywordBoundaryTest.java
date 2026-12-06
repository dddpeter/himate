package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 意图关键词命中边界：纯 ASCII 字母词按词边界匹配，中文词保持子串包含。
 * 子串口径下 "review" 会命中 "preview"、"voice" 会命中 "invoice"，
 * 普通提问被误路由进调研/媒体链路（吃错误的温度档与预算）。
 */
class IntentKeywordBoundaryTest {

    private static boolean hit(String text, String... keywords) {
        // 走 HiMateService.containsAny 的包内可见路径（containsKeyword）
        return HiMateService.containsKeyword(text.toLowerCase(), keywords[0].toLowerCase());
    }

    @Test
    void 英文词不被无关英文词误命中() {
        assertFalse(hit("how to prepare for a preview of the page", "review"), "preview 不应命中 review");
        assertFalse(hit("check the invoice total", "voice"), "invoice 不应命中 voice");
        assertFalse(hit("interview tips", "review"), "interview 不应命中 review");
    }

    @Test
    void 英文词正常命中路径不受影响() {
        assertTrue(hit("帮我 review 一下这段代码", "review"), "独立英文词命中");
        assertTrue(hit("review一下这段代码", "review"), "汉字贴边的英文词命中");
        assertTrue(hit("please review my code", "review"), "句中带空格的英文词命中");
    }

    @Test
    void 中文词保持子串口径() {
        assertTrue(hit("帮我排查一下内存泄漏", "排查"), "中文关键词子串命中");
        assertTrue(hit("调研一下竞品", "调研"), "中文关键词子串命中");
    }
}
