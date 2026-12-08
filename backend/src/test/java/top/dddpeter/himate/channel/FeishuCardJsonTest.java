package top.dddpeter.himate.channel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FeishuCardJson 纯函数单测（PLAN-FEISHU-STREAMING-CARD §3.5）：结构断言 + 防护矩阵关键路径。 */
class FeishuCardJsonTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode parse(String json) throws Exception {
        return JSON.readTree(json);
    }

    // ==================== 三张卡的结构 ====================

    @Test
    void 初始卡携带流式配置与三元素() throws Exception {
        JsonNode card = parse(FeishuCardJson.initialCard());
        assertEquals("2.0", card.path("schema").asText());
        assertTrue(card.path("config").path("streaming_mode").asBoolean());
        assertEquals(70, card.path("config").path("streaming_config").path("print_frequency_ms").path("default").asInt());
        var elements = card.path("body").path("elements");
        assertEquals(3, elements.size());
        assertEquals(FeishuCardJson.PANEL_ELEMENT_ID, elements.get(0).path("element_id").asText());
        assertEquals(FeishuCardJson.ANSWER_ELEMENT_ID, elements.get(1).path("element_id").asText());
        assertEquals(FeishuCardJson.LOADING_ELEMENT_ID, elements.get(2).path("element_id").asText());
        assertEquals("", elements.get(1).path("content").asText());
    }

    @Test
    void 刷新卡必带流式配置且面板展开() throws Exception {
        JsonNode card = parse(FeishuCardJson.refreshCard("answer", "🧠 Agent 过程 · 1 轮",
                List.of("✓ `webSearch` (1.2s)"), "正文快照", false));
        assertTrue(card.path("config").path("streaming_mode").asBoolean(), "流式期全卡必带 streaming_config（漏带打字机死亡）");
        assertTrue(card.path("body").path("elements").get(0).path("expanded").asBoolean());
        assertEquals("正文快照", card.path("body").path("elements").get(1).path("content").asText());
    }

    @Test
    void 降级刷新卡换updateMulti配置() throws Exception {
        JsonNode card = parse(FeishuCardJson.refreshCard("answer", "header", List.of(), "快照", true));
        assertFalse(card.path("config").path("streaming_mode").asBoolean());
        assertTrue(card.path("config").path("update_multi").asBoolean());
    }

    @Test
    void 封卡关流式且带summary与footer() throws Exception {
        JsonNode card = parse(FeishuCardJson.finalCard("🧠 Agent 过程", List.of(),
                "第一行答案\n第二行", "✓ 已完成 · 1 轮 · 2 次工具"));
        assertFalse(card.path("config").path("streaming_mode").asBoolean());
        assertEquals("第一行答案", card.path("config").path("summary").path("content").asText());
        var elements = card.path("body").path("elements");
        assertEquals(3, elements.size());
        assertEquals("✓ 已完成 · 1 轮 · 2 次工具", elements.get(2).path("content").asText());
    }

    @Test
    void minimal封卡无面板() throws Exception {
        JsonNode card = parse(FeishuCardJson.minimalFinalCard("答案", "footer"));
        assertFalse(card.path("config").path("streaming_mode").asBoolean());
        assertEquals(2, card.path("body").path("elements").size());
    }

    @Test
    void settings载荷是JSON字符串形态() {
        String payload = FeishuCardJson.settingsPayload(false, "摘要");
        assertTrue(payload.contains("\"streaming_mode\":false"));
        assertTrue(payload.contains("\"summary\""));
        assertTrue(FeishuCardJson.settingsPayload(true, null).contains("\"streaming_mode\":true"));
    }

    // ==================== 文本加工 ====================

    @Test
    void clamp中文按字节预算rune安全截断() {
        // 每个汉字 3 字节；预算 9 字节 = 恰好 3 个汉字
        String clamped = FeishuCardJson.clamp("汉字测试更多", 9, "");
        assertEquals("汉字测", clamped);
        // 不会劈出半个字符（乱码）
        assertEquals(3, clamped.length());
    }

    @Test
    void clamp超预算加尾注且尾注计入预算() {
        String note = "\n\n…（已截断）";
        String text = "内容很长很长很长很长很长"; // 12 汉字 = 36 字节 > 预算 30
        assertEquals(36, text.getBytes(StandardCharsets.UTF_8).length, "测试数据自检");
        String clamped = FeishuCardJson.clamp(text, 30, note);
        assertTrue(clamped.endsWith(note), "endsNote 实际=" + clamped);
        assertTrue(clamped.getBytes(StandardCharsets.UTF_8).length <= 30,
                "bytes 实际=" + clamped.getBytes(StandardCharsets.UTF_8).length);
    }

    @Test
    void sanitizeImages只放行飞书图片key() {
        String ok = FeishuCardJson.sanitizeImages("![图](img_v2_xxx.png) 保持");
        assertEquals("![图](img_v2_xxx.png) 保持", ok);
        String degraded = FeishuCardJson.sanitizeImages("![截图](https://x/a.png) 后文");
        assertEquals("[截图](https://x/a.png) 后文", degraded);
        // wiki 风格括号 URL 不误截（picoclaw B5）
        String paren = FeishuCardJson.sanitizeImages("![a](https://x/a_(b).png) 尾");
        assertEquals("[a](https://x/a_(b).png) 尾", paren);
        // 无图片快速路径
        assertEquals("普通文本", FeishuCardJson.sanitizeImages("普通文本"));
    }

    @Test
    void summaryOf取首个非空行剥反引号截120() {
        assertEquals("答案首行", FeishuCardJson.summaryOf("\n```\n答案首行\n```\n次行"));
        assertEquals("已完成", FeishuCardJson.summaryOf("   "));
        String long_ = "长".repeat(300);
        String s = FeishuCardJson.summaryOf(long_);
        assertEquals(121, s.length());
        assertTrue(s.endsWith("…"));
    }

    @Test
    void toolLine运行与完成形态() {
        String running = FeishuCardJson.toolLine("webSearch", "{\"query\":\"飞书 卡片\"}", true, null);
        assertTrue(running.startsWith("⏳ `webSearch`"));
        assertTrue(running.contains("飞书 卡片"));
        String done = FeishuCardJson.toolLine("readFile", null, false, 1234L);
        assertEquals("✓ `readFile` (1.234s)", done);
        // name 内反引号换 '（防 markdown 串味）
        String mono = FeishuCardJson.toolLine("we`ird", null, false, null);
        assertEquals("✓ `we'ird`", mono);
        // args 截断
        String long_args = FeishuCardJson.toolLine("t", "x".repeat(200), true, null);
        assertTrue(long_args.length() < 120);
    }

    @Test
    void thinkingBlock缩进截断与空值() {
        assertNull(FeishuCardJson.thinkingBlock("  "));
        String block = FeishuCardJson.thinkingBlock("思考内容");
        assertEquals("  思考内容", block);
        String long_thinking = FeishuCardJson.thinkingBlock("思".repeat(3000));
        assertTrue(long_thinking.length() <= 2000 + 2 + 1);
    }

    @Test
    void panelHeader统计与耗时格式() {
        assertEquals("🧠 Agent 过程", FeishuCardJson.panelHeader(0, 0, 0));
        assertEquals("🧠 Agent 过程 · 2 轮 · 5 次工具 · 45s", FeishuCardJson.panelHeader(2, 5, 45_000));
        assertEquals("🧠 Agent 过程 · 1m05s", FeishuCardJson.panelHeader(0, 0, 65_000));
    }

    // ==================== 用量统计段（PLAN 修订：模型/强度/token/上下文/缓存上卡） ====================

    @Test
    void formatCount万位换算() {
        assertEquals("9999", FeishuCardJson.formatCount(9999));
        assertEquals("1万", FeishuCardJson.formatCount(10_000));
        assertEquals("1.2万", FeishuCardJson.formatCount(12_345));
        assertEquals("12万", FeishuCardJson.formatCount(120_000));
    }

    @Test
    void effortLabel档位中文名() {
        assertEquals("默认", FeishuCardJson.effortLabel(null));
        assertEquals("默认", FeishuCardJson.effortLabel(""));
        assertEquals("低", FeishuCardJson.effortLabel("low"));
        assertEquals("中", FeishuCardJson.effortLabel("medium"));
        assertEquals("高", FeishuCardJson.effortLabel("high"));
        assertEquals("极简", FeishuCardJson.effortLabel("minimal"));
        assertEquals("custom", FeishuCardJson.effortLabel("custom"));
    }

    @Test
    void usageStats缺项优雅省略() {
        assertEquals("glm-5.3-flash · 强度 默认",
                FeishuCardJson.usageStats("glm-5.3-flash", null, null, null, null, null));
        String full = FeishuCardJson.usageStats("glm-5.3-flash", "high", 12_345L, 678L, 9_000L, 34_000L);
        assertTrue(full.contains("glm-5.3-flash"));
        assertTrue(full.contains("强度 高"));
        assertTrue(full.contains("↑1.2万 ↓678"), full);
        assertTrue(full.contains("缓存 9000"), full);
        assertTrue(full.contains("上下文 3.4万"), full);
        // 无输入 token 时不显示缓存段，仅输出
        assertEquals("强度 默认 · ↓5", FeishuCardJson.usageStats(null, "", null, 5L, 9_000L, null));
    }
}
