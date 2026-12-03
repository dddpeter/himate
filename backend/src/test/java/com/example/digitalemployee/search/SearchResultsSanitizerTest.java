package com.example.digitalemployee.search;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SearchResultsSanitizer 单测（去重/截断/缓存三件套，Hello-Agents 14.4.1）。
 */
class SearchResultsSanitizerTest {

    @Test
    void 空输出降级为可读提示() {
        SearchResultsSanitizer s = new SearchResultsSanitizer();
        assertEquals("（搜索无结果）", s.sanitize(null));
        assertEquals("（搜索无结果）", s.sanitize("  "));
    }

    @Test
    void 相同URL去重() {
        SearchResultsSanitizer s = new SearchResultsSanitizer();
        String input = """
                标题A https://example.com/a?id=1 这是第一条
                标题B https://example.com/a?id=2 同路径应去重
                标题C https://example.com/b 不同路径保留
                """;
        String out = s.sanitize(input);
        assertTrue(out.contains("标题A"));
        assertTrue(out.contains("标题C"));
        assertFalse(out.contains("标题B"));
        assertTrue(out.contains("已去重"));
    }

    @Test
    void 超长行截断() {
        SearchResultsSanitizer s = new SearchResultsSanitizer(50, java.time.Duration.ofMinutes(1), 10);
        String longLine = "x".repeat(200);
        String out = s.sanitize(longLine);
        assertEquals(51, out.length());
        assertTrue(out.endsWith("…"));
    }

    @Test
    void 查询缓存命中与过期() {
        SearchResultsSanitizer s = new SearchResultsSanitizer(100, java.time.Duration.ofMillis(50), 10);
        s.cachePut("q1", "cached-result");
        assertEquals("cached-result", s.cacheGet("q1"));
        assertNull(s.cacheGet("q2"));
        try {
            Thread.sleep(80);
        } catch (InterruptedException ignored) {}
        assertNull(s.cacheGet("q1"), "过期后不应命中");
    }
}
