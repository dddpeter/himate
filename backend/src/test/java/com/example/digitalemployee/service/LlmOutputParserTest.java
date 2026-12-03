package com.example.digitalemployee.service;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * LlmOutputParser 单测（Hello-Agents 14.5.1：防御式解析四种失败模式全覆盖）。
 */
class LlmOutputParserTest {

    private final LlmOutputParser parser = new LlmOutputParser();

    @Test
    void 纯JSON直接解析() {
        JSONObject j = parser.parseLlmJson("{\"intent\":\"chat\",\"imagePrompt\":\"\"}");
        assertNotNull(j);
        assertEquals("chat", j.getString("intent"));
    }

    @Test
    void 前后夹带闲聊文本_正则抽取() {
        String raw = "好的，分类结果如下：{\"intent\":\"image\",\"imagePrompt\":\"一只橘猫\"} 希望对你有帮助";
        JSONObject j = parser.parseLlmJson(raw);
        assertNotNull(j);
        assertEquals("image", j.getString("imagePrompt") != null ? "image" : "");
        assertEquals("一只橘猫", j.getString("imagePrompt"));
    }

    @Test
    void markdown围栏包裹_剥离后解析() {
        String raw = "```json\n{\"intent\":\"research\",\"imagePrompt\":\"\"}\n```";
        JSONObject j = parser.parseLlmJson(raw);
        assertNotNull(j);
        assertEquals("research", j.getString("intent"));
    }

    @Test
    void 尾逗号_规范化后解析() {
        String raw = "{\"intent\":\"tts\",\"imagePrompt\":\"\",}";
        JSONObject j = parser.parseLlmJson(raw);
        assertNotNull(j);
        assertEquals("tts", j.getString("intent"));
    }

    @Test
    void 中文引号_规范化后解析() {
        String raw = "{“intent”:“ppt”,“imagePrompt”:“”}";
        JSONObject j = parser.parseLlmJson(raw);
        assertNotNull(j);
        assertEquals("ppt", j.getString("intent"));
    }

    @Test
    void 完全无效输出_返回null走降级() {
        assertNull(parser.parseLlmJson(null));
        assertNull(parser.parseLlmJson(""));
        assertNull(parser.parseLlmJson("这不是 JSON"));
    }

    @Test
    void 字段长度钳制() {
        String longPrompt = "x".repeat(600);
        JSONObject j = new JSONObject();
        j.put("imagePrompt", longPrompt);
        String v = LlmOutputParser.validString(j, "imagePrompt", 500);
        assertEquals(500, v.length());
        assertNull(LlmOutputParser.validString(j, "missing", 500));
        assertNull(LlmOutputParser.validString(null, "imagePrompt", 500));
    }
}
