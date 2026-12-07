package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link SessionTitleService} 标题清洗与兜底截断的纯函数测试。 */
class SessionTitleServiceTest {

    @Test
    void sanitizeStripsQuotesAndMarkdownPrefix() {
        assertEquals("批量重命名图片脚本", SessionTitleService.sanitize("## \"批量重命名图片脚本\""));
        assertEquals("会话标题", SessionTitleService.sanitize("  会话标题  "));
        assertEquals("标题", SessionTitleService.sanitize("《标题》"));
    }

    @Test
    void sanitizeKeepsFirstLineOnly() {
        assertEquals("一行标题", SessionTitleService.sanitize("一行标题\n第二行解释"));
    }

    @Test
    void sanitizeClampsToSafetyNet() {
        String longTitle = "这个标题非常长".repeat(10);
        String out = SessionTitleService.sanitize(longTitle);
        assertEquals(40, out.length());
        assertTrue(out.startsWith("这个标题"));
    }

    @Test
    void sanitizeStripsThinkBlock() {
        // 闭合思考块：剥标签段留正文
        assertEquals("会话标题", SessionTitleService.sanitize("<think>We need title Chinese</think>会话标题"));
        assertEquals("会话标题", SessionTitleService.sanitize("<think>\nreasoning line\n</think>\n会话标题"));
        // 未闭合思考块：整段都是思考，取前缀（空）→ 走兜底
        assertEquals("", SessionTitleService.sanitize("<think>We need output title in Chinese..."));
        // 多个思考块全剥；无开标签的残留闭标签也剥
        assertEquals("标题", SessionTitleService.sanitize("<think>a</think>\n<think>b</think>标题"));
        assertEquals("标题", SessionTitleService.sanitize("标题</think>"));
        assertEquals("标题", SessionTitleService.sanitize("<think >a</think >标题"));
    }

    @Test
    void sanitizeHandlesNullAndBlank() {
        assertEquals("", SessionTitleService.sanitize(null));
        assertEquals("", SessionTitleService.sanitize("   "));
    }

    @Test
    void fallbackKeepsShortTextWhole() {
        assertEquals("你好", SessionTitleService.fallbackTitle("你好"));
    }

    @Test
    void fallbackCutsAtSentenceBoundary() {
        String text = "帮我分析一下这段代码的问题，并给出修复建议。另外还想讨论一下架构演进方向";
        String out = SessionTitleService.fallbackTitle(text);
        assertTrue(out.endsWith("。"));
        assertTrue(out.length() <= 37);
    }

    @Test
    void fallbackAppendsEllipsisWhenNoBoundary() {
        String text = "这是一个没有标点的很长很长很长很长很长很长很长很长的持续文本不会停它还在继续延伸下去";
        String out = SessionTitleService.fallbackTitle(text);
        assertTrue(out.endsWith("…"));
        assertEquals(37, out.length());
    }

    @Test
    void fallbackCollapsesWhitespace() {
        assertEquals("你好 世界", SessionTitleService.fallbackTitle("你好\n  世界"));
    }
}
