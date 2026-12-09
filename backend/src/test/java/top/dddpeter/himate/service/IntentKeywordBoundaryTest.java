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
    void 技术标记贴边不算词边界() {
        // 2026-12-09 事故："ppt-master" 里 "ppt" 贴连字符，与 master 是同一技术词两半，
        // 子串口径下误命中 PPT_KEYS 导致目录替换请求被路由进 PPT 生成
        assertFalse(hit("~/.workbuddy/skills/ppt-master 应该替换到 ~/.agents/skills 下面", "ppt"),
                "ppt-master 不应命中 ppt");
        assertFalse(hit("把 local-ppt provider 的日志拉出来", "ppt"), "local-ppt 不应命中 ppt");
        assertFalse(hit("整理一下 deck.md 的目录结构", "deck"), "deck.md 不应命中 deck");
        assertFalse(hit("检查 api_v2 的兼容性", "api"), "api_v2 不应命中 api");
    }

    @Test
    void 技术词边界不影响正常命中() {
        assertTrue(hit("帮我生成一份 PPT", "ppt"), "独立英文词命中");
        assertTrue(hit("做个关于AI趋势的ppt吧", "ppt"), "汉字贴边的英文词命中");
        assertTrue(hit("ppt 怎么做得精美", "ppt"), "句中带空格的英文词命中");
        assertTrue(hit("讲讲 deck 的设计技巧", "deck"), "独立英文词命中");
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
