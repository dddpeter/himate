package top.dddpeter.himate.channel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FeishuCardJson 纯函数单测（PLAN-FEISHU-STREAMING-CARD §3.5）：结构断言 + 防护矩阵关键路径。 */
class FeishuCardJsonTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static JsonNode parse(String json) throws Exception {
        return JSON.readTree(json);
    }

    /** 面板子元素序列化成平文本（结构断言用：把 lark_md/plain_text/markdown 的 content 拼一起）。 */
    private static String flat(List<Object> children) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Object c : children) {
            sb.append(JSON.writeValueAsString(c)).append('\n');
        }
        return sb.toString();
    }

    private static FeishuCardJson.PanelState state(List<FeishuCardJson.ReasoningRound> rounds,
                                                   List<FeishuCardJson.ToolStep> tools) {
        return new FeishuCardJson.PanelState(rounds, tools, null, null, "", false, null, null, List.of());
    }

    // ==================== 三张卡的结构 ====================

    @Test
    void 初始卡携带流式配置与三元素() throws Exception {
        JsonNode card = parse(FeishuCardJson.initialCard());
        assertEquals("2.0", card.path("schema").asText());
        assertTrue(card.path("config").path("streaming_mode").asBoolean());
        assertEquals(50, card.path("config").path("streaming_config").path("print_frequency_ms").path("default").asInt());
        assertEquals(8, card.path("config").path("streaming_config").path("print_step").path("default").asInt());
        var elements = card.path("body").path("elements");
        assertEquals(3, elements.size());
        assertEquals(FeishuCardJson.PANEL_ELEMENT_ID, elements.get(0).path("element_id").asText());
        assertEquals(FeishuCardJson.ANSWER_ELEMENT_ID, elements.get(1).path("element_id").asText());
        assertEquals(FeishuCardJson.LOADING_ELEMENT_ID, elements.get(2).path("element_id").asText());
        assertEquals("", elements.get(1).path("content").asText());
    }

    @Test
    void 初始卡与刷新卡面板默认展开() throws Exception {
        JsonNode initial = parse(FeishuCardJson.initialCard());
        assertTrue(initial.path("body").path("elements").get(0).path("expanded").asBoolean(),
                "初始卡面板默认展开");
        FeishuCardJson.PanelState st = new FeishuCardJson.PanelState(List.of(), List.of(),
                "webSearch", "{\"q\":\"飞书\"}", "", false, null, null, List.of());
        JsonNode card = parse(FeishuCardJson.refreshCard("answer", "🧠 Agent 过程 · 1 轮",
                st, "正文快照", false));
        assertTrue(card.path("config").path("streaming_mode").asBoolean(), "流式期全卡必带 streaming_config（漏带打字机死亡）");
        assertTrue(card.path("body").path("elements").get(0).path("expanded").asBoolean(),
                "刷新卡面板默认展开");
        assertEquals("正文快照", card.path("body").path("elements").get(1).path("content").asText());
        // 运行中工具渲染在面板里（⏳ + 等宽名 + 参数预览）
        String panelJson = card.path("body").path("elements").get(0).toString();
        assertTrue(panelJson.contains("⏳ `webSearch`（运行中）"), panelJson);
        assertTrue(panelJson.contains("飞书"), panelJson);
    }

    @Test
    void 降级刷新卡换updateMulti配置() throws Exception {
        JsonNode card = parse(FeishuCardJson.refreshCard("answer", "header",
                FeishuCardJson.PanelState.empty(), "快照", true));
        assertFalse(card.path("config").path("streaming_mode").asBoolean());
        assertTrue(card.path("config").path("update_multi").asBoolean());
    }

    @Test
    void 封卡关流式且带summary与footer() throws Exception {
        FeishuCardJson.PanelState st = new FeishuCardJson.PanelState(
                List.of(new FeishuCardJson.ReasoningRound("先想一想", 1200, 1)), List.of(),
                null, null, "", false, null, null, List.of());
        JsonNode card = parse(FeishuCardJson.finalCard("🧠 Agent 过程", st,
                "第一行答案\n第二行", "✓ 已完成 · 1 轮 · 2 次工具"));
        assertFalse(card.path("config").path("streaming_mode").asBoolean());
        assertEquals("第一行答案", card.path("config").path("summary").path("content").asText());
        var elements = card.path("body").path("elements");
        assertEquals(3, elements.size());
        assertEquals("✓ 已完成 · 1 轮 · 2 次工具", elements.get(2).path("content").asText());
        // 有过程内容才渲染面板；面板内推理轮标题可见
        String panelJson = elements.get(0).toString();
        assertTrue(panelJson.contains("✓ 第 1 轮推理 · 1.2s"), panelJson);
        assertTrue(panelJson.contains("先想一想"), "首行预览随标题行");
    }

    @Test
    void 无过程内容封卡不渲染面板() throws Exception {
        JsonNode card = parse(FeishuCardJson.finalCard("🧠 Agent 过程",
                FeishuCardJson.PanelState.empty(), "答案", "footer"));
        var elements = card.path("body").path("elements");
        assertEquals(2, elements.size(), "纯问答不带空面板（答案 + footer 即整卡）");
        assertFalse(elements.toString().contains("collapsible_panel"));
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

    // ==================== 面板时间线（picoclaw 对齐） ====================

    @Test
    void 时间线归并推理轮与工具步骤按发生顺序() throws Exception {
        // round(seq1) → tool(seq2) → round(seq3)：封卡后仍按发生序展示
        List<Object> children = FeishuCardJson.panelChildren(state(
                List.of(new FeishuCardJson.ReasoningRound("第一轮思考\n正文第二行", 500, 1),
                        new FeishuCardJson.ReasoningRound("第三轮思考", 700, 3)),
                List.of(new FeishuCardJson.ToolStep("readFile", "path=a", "ok", 100L, false, 2))),
                FeishuCardJson.PANEL_TEXT_BUDGET);
        String flat = flat(children);
        int toolIdx = flat.indexOf("`readFile`");
        int round2 = flat.indexOf("第 2 轮推理");
        assertTrue(toolIdx >= 0, flat);
        assertTrue(round2 > toolIdx, "seq3 的第二轮推理必须排在 seq2 的工具之后:\n" + flat);
        assertTrue(flat.contains("✓ 第 1 轮推理 · 500ms"), flat);
        assertTrue(flat.contains("第一轮思考"), flat);
        assertFalse(flat.contains("正文第二行"), "推理正文不上卡，只保留首行预览");
    }

    @Test
    void 当前思考轮以进行中样式渲染且不占归档序() throws Exception {
        List<Object> children = FeishuCardJson.panelChildren(
                new FeishuCardJson.PanelState(List.of(), List.of(), null, null, "现场思考", false, null, null, List.of()),
                FeishuCardJson.PANEL_TEXT_BUDGET);
        String flat = flat(children);
        assertTrue(flat.contains("▸ 第 1 轮推理"), "进行中样式 ▸ 橙:\n" + flat);
        assertTrue(flat.contains("现场思考"), flat);
        assertFalse(flat.contains("✓ 第 1 轮推理"), "未归档不带 ✓");
    }

    @Test
    void 等待模型与确认提示行() throws Exception {
        List<Object> children = FeishuCardJson.panelChildren(
                new FeishuCardJson.PanelState(List.of(), List.of(), null, null, "", true,
                        "⚠ 等待确认：删除文件 build/（请在 HiMate 本地窗口批准）", null, List.of()),
                FeishuCardJson.PANEL_TEXT_BUDGET);
        String flat = flat(children);
        assertTrue(flat.contains("⏳ 等待模型继续…"), flat);
        assertTrue(flat.contains("⚠ 等待确认：删除文件 build/"), flat);
        // 思考或运行中工具存在时不渲染等待行（模型明显在动）
        List<Object> thinking = FeishuCardJson.panelChildren(
                new FeishuCardJson.PanelState(List.of(), List.of(), null, null, "正在想", true, null, null, List.of()),
                FeishuCardJson.PANEL_TEXT_BUDGET);
        assertFalse(flat(thinking).contains("等待模型继续"), "思考期不显示等待行");
    }

    @Test
    void 工具步骤单行摘要不含结果() throws Exception {
        List<Object> children = FeishuCardJson.panelChildren(state(List.of(),
                List.of(new FeishuCardJson.ToolStep("webSearch", "query=飞书卡片", "3 条结果", 1200L, false, 1))),
                FeishuCardJson.PANEL_TEXT_BUDGET);
        String flat = flat(children);
        assertTrue(flat.contains("✓"), flat);
        assertTrue(flat.contains("`webSearch`"), flat);
        assertTrue(flat.contains("query=飞书卡片"), "参数摘要上卡:\n" + flat);
        assertTrue(flat.contains("1.2s"), "耗时随行:\n" + flat);
        assertFalse(flat.contains("3 条结果"), "结果不上卡（对齐页面 ToolRow 收起态）");
    }

    @Test
    void 连续三个以上工具折叠成组摘要() throws Exception {
        List<Object> children = FeishuCardJson.panelChildren(state(List.of(),
                List.of(new FeishuCardJson.ToolStep("readFile", "a", "ok", 100L, false, 1),
                        new FeishuCardJson.ToolStep("readFile", "b", "ok", 100L, false, 2),
                        new FeishuCardJson.ToolStep("grep", "c", "ok", 200L, false, 3))),
                FeishuCardJson.PANEL_TEXT_BUDGET);
        String flat = flat(children);
        assertTrue(flat.contains("🔧 readFile ×2 · grep · 3 次调用"), "组摘要按名计数:\n" + flat);
        assertTrue(flat.contains("400ms"), "组内总耗时:\n" + flat);
        assertFalse(flat.contains("`readFile`"), "折叠后不逐条展开");
    }

    @Test
    void 工具失败红色标记与错误标签() throws Exception {
        List<Object> children = FeishuCardJson.panelChildren(state(List.of(),
                List.of(new FeishuCardJson.ToolStep("shell", "cmd",
                        "执行失败：命令超时\n细节行", 500L, true, 1))),
                FeishuCardJson.PANEL_TEXT_BUDGET);
        String flat = flat(children);
        assertTrue(flat.contains("✕"), flat);
        assertTrue(flat.contains("执行失败：命令超时"), "错误首行上卡:\n" + flat);
        assertFalse(flat.contains("细节行"), "错误正文第二行不上卡");
        assertTrue(flat.contains("'red'"), flat);
    }

    @Test
    void 超条数丢最旧并给折叠提示() throws Exception {
        List<FeishuCardJson.ReasoningRound> rounds = new ArrayList<>();
        List<FeishuCardJson.ToolStep> tools = new ArrayList<>();
        for (int i = 1; i <= FeishuCardJson.MAX_REASONING_ROUNDS + 3; i++) {
            rounds.add(new FeishuCardJson.ReasoningRound("思考" + i, 100, i));
        }
        for (int i = 1; i <= FeishuCardJson.MAX_TOOL_STEPS + 2; i++) {
            tools.add(new FeishuCardJson.ToolStep("t" + i, null, "ok", 1L, false, 100 + i));
        }
        List<Object> children = FeishuCardJson.panelChildren(state(rounds, tools),
                FeishuCardJson.PANEL_TEXT_BUDGET);
        String flat = flat(children);
        assertTrue(flat.contains("⚡ 已折叠：3 轮早期推理、2 步早期操作"), flat);
        assertFalse(flat.contains("思考3"), "最旧的已丢弃（思考1-3）");
        assertTrue(flat.contains("思考" + (FeishuCardJson.MAX_REASONING_ROUNDS + 3)), "最新的保留");
    }

    @Test
    void 折叠早期轮后轮次序号仍连续正确() throws Exception {
        // 25 轮（上限 20）→ 折叠最旧 5 轮；保留段第 1 条应标「第 6 轮」而非「第 1 轮」
        List<FeishuCardJson.ReasoningRound> rounds = new ArrayList<>();
        for (int i = 1; i <= FeishuCardJson.MAX_REASONING_ROUNDS + 5; i++) {
            rounds.add(new FeishuCardJson.ReasoningRound("思考" + i, 100, i));
        }
        List<Object> children = FeishuCardJson.panelChildren(state(rounds, List.of()),
                FeishuCardJson.PANEL_TEXT_BUDGET);
        String flat = flat(children);
        assertTrue(flat.contains("⚡ 已折叠：5 轮早期推理"), flat);
        assertTrue(flat.contains("第 6 轮推理"), "保留段首条按含折叠轮计序:\n" + flat);
        assertFalse(flat.contains("第 1 轮推理"), "不应回退到局部下标编号:\n" + flat);
        assertTrue(flat.contains("第 " + (FeishuCardJson.MAX_REASONING_ROUNDS + 5) + " 轮推理"), flat);
    }

    @Test
    void 折叠后现场思考轮序号接在保留段之后() throws Exception {
        List<FeishuCardJson.ReasoningRound> rounds = new ArrayList<>();
        for (int i = 1; i <= FeishuCardJson.MAX_REASONING_ROUNDS + 2; i++) {
            rounds.add(new FeishuCardJson.ReasoningRound("思考" + i, 100, i));
        }
        List<Object> children = FeishuCardJson.panelChildren(
                new FeishuCardJson.PanelState(rounds, List.of(), null, null, "现场思考", false,
                        null, null, List.of()),
                FeishuCardJson.PANEL_TEXT_BUDGET);
        String flat = flat(children);
        assertTrue(flat.contains("▸ 第 " + (FeishuCardJson.MAX_REASONING_ROUNDS + 3) + " 轮推理"),
                "折叠 2 轮 + 保留 20 轮 → 现场轮 = 23:\n" + flat);
    }

    @Test
    void 缓存比例在输入token为0时不溢出() {
        // 部分网关首跳 inputTokens=0：除零得 Infinity → Math.round 溢出成 Long.MAX_VALUE
        String zero = FeishuCardJson.usageStats(null, null, 0L, 10L, 500L, null, null);
        assertFalse(zero.contains("缓存"), "除零不显示缓存段: " + zero);
        assertFalse(zero.contains("9223372036854775807"), "不得溢出: " + zero);
        assertTrue(zero.contains("↑0 ↓10"), zero);
    }

    @Test
    void 空卡终态卡无面板且关流式() throws Exception {
        JsonNode card = parse(FeishuCardJson.emptyFinalCard("⚠ 已停止"));
        assertFalse(card.path("config").path("streaming_mode").asBoolean(), "终态卡必须关流式");
        assertEquals("已完成", card.path("config").path("summary").path("content").asText());
        var elements = card.path("body").path("elements");
        assertEquals(2, elements.size(), "占位 + footer，无面板");
        assertTrue(elements.get(0).path("content").asText().contains("没有产出可见回复"));
        assertEquals("⚠ 已停止", elements.get(1).path("content").asText());
    }

    @Test
    void 文本预算超限先压最旧条目预览() {
        List<FeishuCardJson.ReasoningRound> rounds = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            rounds.add(new FeishuCardJson.ReasoningRound("轮" + i + "：" + "长".repeat(4000), 100, i));
        }
        List<FeishuCardJson.ToolStep> tools = new ArrayList<>();
        // 每轮预览 40 字×3B=120B，5 轮 600B；预算 300B 只容 2 轮半 → 最旧 3 轮压为「…」
        FeishuCardJson.applyPanelTextBudget(rounds, tools, 300);
        assertEquals("…", rounds.get(0).text(), "最旧压为省略号");
        assertEquals("…", rounds.get(2).text());
        assertTrue(rounds.get(3).text().contains("长"), "预算内容纳的轮次保留原文");
    }

    // ==================== 纯文本加工 ====================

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
    void looksLikeToolError前缀启发式() {
        assertTrue(FeishuCardJson.looksLikeToolError("执行失败：命令超时"));
        assertTrue(FeishuCardJson.looksLikeToolError("  【工具调用失败】MCP 工具「x」…"));
        assertFalse(FeishuCardJson.looksLikeToolError("ok"));
        assertFalse(FeishuCardJson.looksLikeToolError(null));
        assertFalse(FeishuCardJson.looksLikeToolError("前面有执行失败字样但不在开头"));
    }

    @Test
    void monoToolName反引号防串味() {
        assertEquals("`webSearch`", FeishuCardJson.monoToolName("webSearch"));
        assertEquals("`we'ird`", FeishuCardJson.monoToolName("we`ird"));
        assertEquals("`tool`", FeishuCardJson.monoToolName(null));
    }

    @Test
    void elapsedLabel三档格式() {
        assertEquals("900ms", FeishuCardJson.elapsedLabel(900));
        assertEquals("1.2s", FeishuCardJson.elapsedLabel(1234));
        assertEquals("1m5s", FeishuCardJson.elapsedLabel(65_000));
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
        assertEquals("9999", FeishuCardJson.formatCount(9_999));
        assertEquals("10K", FeishuCardJson.formatCount(10_000));
        assertEquals("12.3K", FeishuCardJson.formatCount(12_345));
        assertEquals("120K", FeishuCardJson.formatCount(120_000));
        assertEquals("1M", FeishuCardJson.formatCount(1_000_000));
        assertEquals("1.3M", FeishuCardJson.formatCount(1_310_720));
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
        assertEquals("<font color='blue-300'>glm-5.3-flash</font> <font color='grey'>·</font> "
                        + "<font color='grey'>强度 默认</font>",
                FeishuCardJson.usageStats("glm-5.3-flash", null, null, null, null, null, null));
        String full = FeishuCardJson.usageStats("glm-5.3-flash", "high", 12_345L, 678L, 9_000L, 34_000L, 131_072L);
        assertTrue(full.contains("glm-5.3-flash"));
        assertTrue(full.contains("强度 高"));
        assertTrue(full.contains("↑12.3K ↓678"), full);
        // 缓存显示命中比例（9000/12345 ≈ 73%）
        assertTrue(full.contains("缓存 73%"), full);
        // 上下文显示「用量/总窗口」（131072 → 131.1K）
        assertTrue(full.contains("上下文 34K/131.1K"), full);
        // 总窗口缺省时退回只显示用量
        assertEquals("<font color='grey'>强度 默认</font> <font color='grey'>·</font> "
                        + "<font color='grey'>↓5</font>",
                FeishuCardJson.usageStats(null, "", null, 5L, 9_000L, null, null));
        assertEquals("<font color='grey'>强度 默认</font> <font color='grey'>·</font> "
                        + "<font color='grey'>上下文 100</font>",
                FeishuCardJson.usageStats(null, "", null, null, null, 100L, null));
    }

    @Test
    void durationLabel秒与分钟格式() {
        assertEquals("0s", FeishuCardJson.durationLabel(0));
        assertEquals("17s", FeishuCardJson.durationLabel(17_900));
        assertEquals("1m05s", FeishuCardJson.durationLabel(65_000));
        assertEquals("0s", FeishuCardJson.durationLabel(-5));
    }

    @Test
    void completedFooter单轮无工具不显示轮次工具噪音() {
        String footer = FeishuCardJson.completedFooter("glm-5.3-flash", null, 12_345L, 678L,
                null, 34_000L, 131_072L, 1, 0, 17_000);
        assertTrue(footer.startsWith("<font color='green'>✓ 已完成</font>"), footer);
        assertTrue(footer.contains("glm-5.3-flash"), footer);
        assertTrue(footer.contains("强度 默认"), footer);
        assertTrue(footer.contains("↑12.3K ↓678"), footer);
        assertTrue(footer.contains("上下文 34K/131.1K"), footer);
        assertTrue(footer.contains("⏱ 17s"), footer);
        assertFalse(footer.contains("轮"), "单轮不显示轮次噪音");
        assertFalse(footer.contains("次工具"), "零工具不显示工具段");
    }

    @Test
    void completedFooter多步任务补轮次与工具徽记() {
        String footer = FeishuCardJson.completedFooter("m", "high", 1L, 2L, null, null, null, 3, 5, 65_000);
        assertTrue(footer.contains("⟳ 3 轮"), footer);
        assertTrue(footer.contains("🔧 5 次工具"), footer);
        assertTrue(footer.contains("⏱ 1m05s"), footer);
    }

    // ==================== 面板 JSON 体积防护 ====================

    @Test
    void 面板预算梯降保全卡不破30KB() throws Exception {
        // 3 轮 2000 字推理 + 2 步 600 字结果 + 25.5KB 答案：面板与答案共享 30KB 卡预算 → 梯降收缩
        List<FeishuCardJson.ReasoningRound> rounds = new ArrayList<>();
        List<FeishuCardJson.ToolStep> tools = new ArrayList<>();
        for (int i = 1; i <= 3; i++) {
            rounds.add(new FeishuCardJson.ReasoningRound("轮" + i + "：" + "思".repeat(2000), 100, i));
        }
        for (int i = 1; i <= 2; i++) {
            tools.add(new FeishuCardJson.ToolStep("t" + i, null, "结".repeat(600), 100L, false, 10 + i));
        }
        String answer = "字".repeat(8500);
        String card = FeishuCardJson.finalCard("🧠 Agent 过程", state(rounds, tools), answer, "footer");
        assertTrue(card.getBytes(StandardCharsets.UTF_8).length <= FeishuCardJson.CARD_JSON_BUDGET,
                "梯降后必须 ≤29.5KB，实际=" + card.getBytes(StandardCharsets.UTF_8).length);
        assertTrue(card.contains("第 3 轮推理"), "收缩保结构：轮次标题恒在");
        // 单行摘要后时间线极小：预算内无需收缩，全部轮次保留原文预览
        List<Object> children = FeishuCardJson.panelChildren(state(rounds, tools),
                FeishuCardJson.PANEL_TEXT_BUDGET);
        String flat = flat(children);
        assertFalse(flat.contains("…（内容过长已省略）"), flat);
        assertTrue(flat.contains("第 3 轮推理"), flat);
    }

    @Test
    void 思考流多轮归档封卡保留全部轮次() throws Exception {
        // streamer 语义（锁内归档口径）在这里以纯状态复刻：两轮归档 + 末轮 thinking → 封卡三段齐全
        List<Object> children = FeishuCardJson.panelChildren(
                new FeishuCardJson.PanelState(
                        List.of(new FeishuCardJson.ReasoningRound("第一轮全文", 800, 1)),
                        List.of(new FeishuCardJson.ToolStep("readFile", "path=Main.java", "找到 3 处", 200L, false, 2)),
                        null, null, "第二轮现场思考", false, null, null, List.of()),
                FeishuCardJson.PANEL_TEXT_BUDGET);
        String flat = flat(children);
        assertTrue(flat.contains("✓ 第 1 轮推理 · 800ms"), flat);
        assertTrue(flat.contains("第一轮全文"), flat);
        assertTrue(flat.contains("path=Main.java"), "参数摘要上卡");
        assertFalse(flat.contains("找到 3 处"), "结果不上卡");
        assertTrue(flat.contains("▸ 第 2 轮推理"), "归档 1 轮后现场轮序号 = 2:\n" + flat);
        assertTrue(flat.contains("第二轮现场思考"), flat);
    }

    // ==================== Map 结构小自检 ====================

    @Test
    void panelState空快照与内容判定() {
        assertFalse(FeishuCardJson.PanelState.empty().hasContent());
        assertTrue(new FeishuCardJson.PanelState(List.of(), List.of(), "t", null, "", false, null, null, List.of()).hasContent(),
                "运行中工具算内容");
        assertTrue(new FeishuCardJson.PanelState(List.of(), List.of(), null, null, "想", false, null, null, List.of()).hasContent(),
                "现场思考算内容");
        assertTrue(new FeishuCardJson.PanelState(List.of(), List.of(), null, null, "", false, "⚠ 等待确认：x", null, List.of()).hasContent(),
                "确认提示算内容");
    }

    @Test
    void 时间线标题元素结构div图标文本() throws Exception {
        Map<String, Object> title = FeishuCardJson.reasoningRoundTitle(1, 1200, true, null);
        assertEquals("div", title.get("tag"));
        assertEquals("standard_icon", ((Map<?, ?>) title.get("icon")).get("tag"));
        assertEquals("lark_md", ((Map<?, ?>) title.get("text")).get("tag"));
        String content = (String) ((Map<?, ?>) title.get("text")).get("content");
        assertEquals("<font color='green'>**✓ 第 1 轮推理 · 1.2s**</font>", content);
    }
}
