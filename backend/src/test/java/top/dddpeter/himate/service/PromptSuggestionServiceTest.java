package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 快捷提示词推荐的纯函数部分测试（提示词组装 / 输出解析）。
 * LLM 调用本身由默认档案驱动，测试只覆盖可确定的解析与钳制逻辑。
 */
class PromptSuggestionServiceTest {

    @Test
    void promptCarriesBothModesAndLengthConstraint() {
        String p = PromptSuggestionService.prompt("帮我看下这个日志", "日志里是连接超时");
        assertTrue(p.contains("延伸本轮"), "提示词须点名『延伸本轮』一类");
        assertTrue(p.contains("彻底转向"), "提示词须点名『彻底转向』一类");
        assertTrue(p.contains(String.valueOf(PromptSuggestionService.MAX_ITEM_CHARS)), "提示词须带每条字数上限");
        assertTrue(p.contains("帮我看下这个日志"), "用户消息须进提示词");
        assertTrue(p.contains("日志里是连接超时"), "助手回复须进提示词");
    }

    @Test
    void parseStripsNumberingQuotesAndCapsAtFive() {
        String raw = "1. 展开讲讲超时原因\n2) 给个排查命令\n- 换个话题聊聊部署\n4. 第四条保留\n5. 第五条保留\n6. 第六条应被截掉";
        List<String> out = PromptSuggestionService.parse(raw);
        assertEquals(
                List.of("展开讲讲超时原因", "给个排查命令", "换个话题聊聊部署", "第四条保留", "第五条保留"),
                out,
                "第 6 条须被截掉，最多保留 5 条");
    }

    @Test
    void parseDeduplicatesAndClampsLength() {
        String longItem = "这是一条非常长的推荐文案需要被钳制到二十个字以内的样子";
        String raw = "重复项\n重复项\n" + longItem;
        List<String> out = PromptSuggestionService.parse(raw);
        assertEquals(2, out.size(), "重复项应去重");
        assertEquals(PromptSuggestionService.MAX_ITEM_CHARS, out.get(1).length(), "超长条目须钳制到上限");
    }

    @Test
    void parseStripsInlineThinkingBlock() {
        String raw = "<think>我先想想用户想要什么</think>\n要个示例\n换个话题";
        List<String> out = PromptSuggestionService.parse(raw);
        assertEquals(List.of("要个示例", "换个话题"), out, "内联思考块须剥离，不混进推荐");
    }

    @Test
    void parseReturnsEmptyForNullOrBlank() {
        assertTrue(PromptSuggestionService.parse(null).isEmpty());
        assertTrue(PromptSuggestionService.parse("   \n  ").isEmpty());
    }

    @Test
    void parseKeepsResultFreeOfEmptyItems() {
        List<String> out = PromptSuggestionService.parse("---\n\n。。。\n有内容");
        assertFalse(out.contains(""), "不得产出空条目");
        assertEquals(List.of("有内容"), out);
    }

    @Test
    void parseKeepsContentStartingWithDigits() {
        // 数字开头的推荐词不得被编号剥离规则吃掉首字符（"3 个方案对比" → "个方案对比"）
        String raw = "3 个方案对比\n2026年趋势怎么看\n2) 帮我改一下";
        List<String> out = PromptSuggestionService.parse(raw);
        assertEquals(List.of("3 个方案对比", "2026年趋势怎么看", "帮我改一下"), out);
    }
}
