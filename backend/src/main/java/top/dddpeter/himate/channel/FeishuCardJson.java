package top.dddpeter.himate.channel;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 飞书流式卡片 JSON 构建（PLAN-FEISHU-STREAMING-CARD §3.5）：schema 2.0，结构照搬 picoclaw
 * feishu_stream_card.go 的 v1 简化版。全部纯函数（Map 组装 + Jackson 序列化，禁手拼转义），
 * 供单测快照断言。
 *
 * <p>不可破约束：流式期的<b>每张全卡必带 streaming_config</b>（漏带 = 打字机静默死亡，picoclaw 实证）；
 * streamingLost 降级卡换 update_multi 配置；封卡 config streaming_mode=false。
 */
final class FeishuCardJson {

    /** answer 打字机元素 id（元素级流式写寻址用）。 */
    static final String ANSWER_ELEMENT_ID = "answer_content";
    static final String PANEL_ELEMENT_ID = "agent_process_panel";
    static final String LOADING_ELEMENT_ID = "loading_icon";

    /** 封卡正文预算（30KB 全卡上限 - 脚手架余量，picoclaw B1 教训）。 */
    static final int ANSWER_CARD_BUDGET = 24 * 1024;
    /** 封卡彻底失败后的 minimal 卡硬预算。 */
    static final int MINIMAL_BUDGET = 12 * 1024;
    /** 刷新卡 answer 快照预算（纯显示层，打字机元素仍收全文，picoclaw 口径）。 */
    static final int REFRESH_SNAPSHOT_BUDGET = 12 * 1024;
    /** 刷新卡全卡 JSON 本地预检上限（飞书硬限 30KB）。 */
    static final int CARD_JSON_BUDGET = 29_500;
    /** 思考块字符截断。 */
    static final int THINKING_MAX_CHARS = 2000;
    /** 工具行/思考块展示上限（超出丢最旧 + 折叠提示行；v1 元素数恒定可控，不做递归元素计数）。 */
    static final int MAX_PANEL_LINES = 20;
    /** 工具 args 预览截断。 */
    static final int ARGS_PREVIEW_MAX = 80;

    private static final ObjectMapper JSON = new ObjectMapper();

    /** markdown 图片引用：URL 部分允许一层括号配平（wiki 风格），禁空白防同行多图粘连（picoclaw B5）。 */
    private static final Pattern IMAGE_REF =
            Pattern.compile("!\\[[^\\]]*\\]\\(((?:[^()\\s]|\\([^()\\s]*\\))+)\\)");

    private FeishuCardJson() {
    }

    // ==================== config ====================

    /** 流式配置：飞书原生打字机节奏。流式期每张全卡必带（刷新卡/初始卡同源产出，不可能漏）。 */
    static Map<String, Object> streamingConfig() {
        Map<String, Object> streaming = new LinkedHashMap<>();
        streaming.put("print_frequency_ms", Map.of("default", 70));
        streaming.put("print_step", Map.of("default", 4));
        streaming.put("print_strategy", "delay");
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("width_mode", "fill");
        config.put("streaming_mode", true);
        config.put("streaming_config", streaming);
        config.put("locales", List.of("zh_cn", "en_us"));
        config.put("summary", i18n("正在思考…", "Processing…"));
        return config;
    }

    /** 降级配置（streamingLost）：服务端已关流式，携带 streaming 配置反而会尝试重入。 */
    static Map<String, Object> degradedConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("update_multi", true);
        config.put("width_mode", "fill");
        return config;
    }

    /** 封卡配置：关流式 + 会话列表 summary（首行截断）。 */
    static Map<String, Object> sealedConfig(String summary) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("width_mode", "fill");
        config.put("streaming_mode", false);
        config.put("update_multi", true);
        config.put("summary", i18n(summary, summary));
        return config;
    }

    private static Map<String, Object> i18n(String zh, String en) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("content", zh);
        m.put("i18n_content", Map.of("zh_cn", zh, "en_us", en));
        return m;
    }

    // ==================== 元素 ====================

    private static Map<String, Object> markdownElement(String elementId, String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tag", "markdown");
        m.put("content", content);
        m.put("text_align", "left");
        m.put("text_size", "normal_v2");
        m.put("element_id", elementId);
        return m;
    }

    /** 过程面板：expanded + 灰字统计头 + 内容行（空行占位保骨架）。 */
    private static Map<String, Object> panel(String header, List<String> lines, boolean expanded) {
        List<Object> children = new ArrayList<>();
        for (String line : lines) {
            children.add(markdownElement(null, line));
        }
        if (children.isEmpty()) {
            children.add(markdownElement(null, " "));
        }
        Map<String, Object> title = new LinkedHashMap<>();
        title.put("tag", "plain_text");
        title.put("content", header);
        title.put("i18n_content", Map.of("zh_cn", header, "en_us", header));
        title.put("text_color", "grey");
        title.put("text_size", "notation");
        Map<String, Object> headerEl = new LinkedHashMap<>();
        headerEl.put("title", title);
        headerEl.put("vertical_align", "center");
        headerEl.put("icon", Map.of("tag", "standard_icon", "token", "down-small-ccm_outlined",
                "size", "16px 16px", "color", "grey"));
        headerEl.put("icon_position", "right");
        headerEl.put("icon_expanded_angle", -180);

        Map<String, Object> panel = new LinkedHashMap<>();
        panel.put("tag", "collapsible_panel");
        panel.put("expanded", expanded);
        panel.put("header", headerEl);
        panel.put("border", Map.of("color", "grey", "corner_radius", "10px"));
        panel.put("vertical_spacing", "4px");
        panel.put("padding", "12px 12px 8px 12px");
        panel.put("elements", children);
        panel.put("element_id", PANEL_ELEMENT_ID);
        return panel;
    }

    /** 状态行（div+icon+plain_text）：元素 API 写不了 div（300313），phase 只能经全卡刷新送达。 */
    private static Map<String, Object> loadingElement(String phase) {
        String zh;
        String en;
        String color;
        switch (phase == null ? "" : phase) {
            case "thinking" -> {
                zh = "🧠 正在思考…";
                en = "Thinking…";
                color = "orange-300";
            }
            case "answer" -> {
                zh = "✍ 正在生成回答…";
                en = "Generating answer…";
                color = "orange-300";
            }
            default -> {
                zh = "正在加载上下文…";
                en = "Loading context…";
                color = "grey";
            }
        }
        Map<String, Object> text = new LinkedHashMap<>();
        text.put("tag", "plain_text");
        text.put("content", zh);
        text.put("text_size", "notation");
        text.put("text_color", color);
        text.put("i18n_content", Map.of("zh_cn", zh, "en_us", en));
        Map<String, Object> el = new LinkedHashMap<>();
        el.put("tag", "div");
        el.put("icon", Map.of("tag", "standard_icon", "token", "time_outlined", "size", "14px 14px"));
        el.put("text", text);
        el.put("element_id", LOADING_ELEMENT_ID);
        return el;
    }

    private static Map<String, Object> card(Map<String, Object> config, List<Object> elements) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("elements", elements);
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("schema", "2.0");
        card.put("config", config);
        card.put("body", body);
        return card;
    }

    private static String write(Map<String, Object> card) {
        try {
            return JSON.writeValueAsString(card);
        } catch (Exception e) {
            // Map 序列化不会失败（无非序列化对象）；防御性兜底返回最小可封卡
            return "{\"schema\":\"2.0\",\"config\":{\"streaming_mode\":false},\"body\":{\"elements\":[]}}";
        }
    }

    // ==================== 三张卡 ====================

    /** 初始卡：面板占位 + 空答案 + loading。 */
    static String initialCard() {
        List<Object> elements = new ArrayList<>();
        elements.add(panel("🧠 Agent 过程", List.of(), true));
        elements.add(markdownElement(ANSWER_ELEMENT_ID, ""));
        elements.add(loadingElement(""));
        return write(card(streamingConfig(), elements));
    }

    /**
     * 刷新卡（流式期全卡更新）：面板展开 + answer 快照 + 状态行。
     *
     * @param streamingLost true 时 config 换降级配置（update_multi）
     */
    static String refreshCard(String phase, String header, List<String> lines,
                              String answerSnapshot, boolean streamingLost) {
        List<Object> elements = new ArrayList<>();
        elements.add(panel(header, lines, true));
        elements.add(markdownElement(ANSWER_ELEMENT_ID, clamp(answerSnapshot, REFRESH_SNAPSHOT_BUDGET,
                "\n\n…（内容过长已省略，完成后见下文）")));
        elements.add(loadingElement(phase));
        return write(card(streamingLost ? degradedConfig() : streamingConfig(), elements));
    }

    /**
     * 封卡：面板折叠 + clamp 后全文 + footer + 关流式 + summary。answer 由调用方先 clamp（余量另行补发）。
     */
    static String finalCard(String header, List<String> lines, String answer, String footer) {
        List<Object> elements = new ArrayList<>();
        elements.add(panel(header, lines, false));
        elements.add(markdownElement(ANSWER_ELEMENT_ID, answer));
        elements.add(markdownElement(null, footer));
        return write(card(sealedConfig(summaryOf(answer)), elements));
    }

    /** minimal 封卡（final 被拒的兜底）：无面板，answer 由调用方 clamp 到 {@link #MINIMAL_BUDGET}。 */
    static String minimalFinalCard(String answer, String footer) {
        List<Object> elements = new ArrayList<>();
        elements.add(markdownElement(ANSWER_ELEMENT_ID, answer));
        elements.add(markdownElement(null, footer));
        return write(card(sealedConfig(summaryOf(answer)), elements));
    }

    /** closeStreaming/重开流式的 settings 载荷（settings API 收 JSON 字符串）。 */
    static String settingsPayload(boolean streamingMode, String summary) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("streaming_mode", streamingMode);
        if (summary != null && !summary.isBlank()) {
            config.put("summary", i18n(summary, summary));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("config", config);
        try {
            return JSON.writeValueAsString(payload);
        } catch (Exception e) {
            return "{\"config\":{\"streaming_mode\":" + streamingMode + "}}";
        }
    }

    // ==================== 纯文本加工 ====================

    /**
     * 图片引用清洗：仅放行真实飞书 image_key（img_v2_/img_v3_），其余 {@code ![alt](x)} 降级为
     * 链接 {@code [alt](x)}——非法 key 会让整卡校验失败（200570），一张坏图毁一张卡。
     */
    static String sanitizeImages(String content) {
        if (content == null || !content.contains("!(") && !content.contains("![")) {
            return content == null ? "" : content;
        }
        Matcher m = IMAGE_REF.matcher(content);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String ref = m.group();
            String key = m.group(1);
            m.appendReplacement(sb, Matcher.quoteReplacement(
                    key.startsWith("img_v2_") || key.startsWith("img_v3_") ? ref : ref.substring(1)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 封卡 clamp 的返回：inCard=卡内显示文本（含尾注），remainder=需分段补发的余量。 */
    record ClampedAnswer(String inCard, String remainder) {
    }

    /**
     * rune 安全截断（不劈代理对/不劈多字节）+ 余量分离：超预算在尾注前截断。
     * 尾注计入预算（超限递归裁尾注本身时保底硬切）。
     */
    static ClampedAnswer clampWithRemainder(String text, int budgetBytes, String tailNote) {
        if (text == null) {
            return new ClampedAnswer("", "");
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= budgetBytes) {
            return new ClampedAnswer(text, "");
        }
        String note = tailNote == null ? "" : tailNote;
        int noteBytes = note.getBytes(StandardCharsets.UTF_8).length;
        int limit = budgetBytes - noteBytes;
        if (limit <= 0) {
            // 预算连尾注都装不下：硬切到预算（尾注丢弃），余量从切点起
            int chars = cutCharsOnRune(text, budgetBytes);
            return new ClampedAnswer(text.substring(0, chars), text.substring(chars));
        }
        int chars = cutCharsOnRune(text, limit);
        return new ClampedAnswer(text.substring(0, chars) + note, text.substring(chars));
    }

    /** 简化版：只要卡内文本（无余量需求）。 */
    static String clamp(String text, int budgetBytes, String tailNote) {
        return clampWithRemainder(text, budgetBytes, tailNote).inCard();
    }

    private static int cutCharsOnRune(String text, int budgetBytes) {
        long acc = 0;
        int chars = 0;
        int i = 0;
        while (i < text.length()) {
            int cp = text.codePointAt(i);
            int width = cp <= 0x7F ? 1 : cp <= 0x7FF ? 2 : cp <= 0xFFFF ? 3 : 4;
            if (acc + width > budgetBytes) {
                break;
            }
            acc += width;
            chars += Character.charCount(cp);
            i += Character.charCount(cp);
        }
        return chars;
    }

    /** 会话列表 summary：首个非空行，剥代码围栏反引号，截 120 字符（picoclaw feishuCardSummary 口径）。 */
    static String summaryOf(String answer) {
        if (answer == null || answer.isBlank()) {
            return "已完成";
        }
        for (String line : answer.split("\n")) {
            String t = line.replace("`", "").trim();
            if (!t.isEmpty()) {
                return t.length() > 120 ? t.substring(0, 120) + "…" : t;
            }
        }
        return "已完成";
    }

    /** 工具时间线行：运行中 ⏳ + args 预览；完成 ✓ + 耗时。name 内反引号换 '（防 markdown 串味）。 */
    static String toolLine(String name, String args, boolean running, Long durationMs) {
        String mono = name == null ? "tool" : name.replace("`", "'");
        String preview = args == null ? "" : args.replaceAll("\\s+", " ").trim();
        if (preview.length() > ARGS_PREVIEW_MAX) {
            preview = preview.substring(0, ARGS_PREVIEW_MAX) + "…";
        }
        if (running) {
            return "⏳ `" + mono + "`" + (preview.isEmpty() ? "" : " " + preview);
        }
        String cost = durationMs == null ? "" : " (" + (durationMs / 1000.0) + "s)";
        return "✓ `" + mono + "`" + cost;
    }

    /** 思考块：缩进两格 + 截断（面板文本预算的主消耗方）。 */
    static String thinkingBlock(String thinking) {
        if (thinking == null || thinking.isBlank()) {
            return null;
        }
        String t = thinking.replaceAll("\\s+", " ").trim();
        if (t.length() > THINKING_MAX_CHARS) {
            t = t.substring(0, THINKING_MAX_CHARS) + "…";
        }
        return "  " + t;
    }

    /** 面板统计头：🧠 Agent 过程 · N 轮 · M 次工具 · 耗时。 */
    static String panelHeader(int rounds, int tools, long elapsedMs) {
        StringBuilder sb = new StringBuilder("🧠 Agent 过程");
        if (rounds > 0) {
            sb.append(" · ").append(rounds).append(" 轮");
        }
        if (tools > 0) {
            sb.append(" · ").append(tools).append(" 次工具");
        }
        long sec = elapsedMs / 1000;
        if (sec >= 60) {
            sb.append(" · ").append(sec / 60).append("m").append(String.format("%02ds", sec % 60));
        } else if (sec > 0) {
            sb.append(" · ").append(sec).append("s");
        }
        return sb.toString();
    }

    // ==================== 用量统计（封卡 footer，PLAN 修订：模型/强度/token/上下文/缓存上卡） ====================

    /** 计数格式化：≥1万 以「x.x万」呈现（去尾随 .0），否则原样。 */
    static String formatCount(long n) {
        if (n < 10000) {
            return String.valueOf(n);
        }
        double v = n / 10000.0;
        String s = v == Math.floor(v) ? String.valueOf((long) v) : String.format("%.1f", v);
        return s + "万";
    }

    /** 推理强度档位中文名（对齐前端选择器；未知值原样、空=默认强度）。 */
    static String effortLabel(String effort) {
        if (effort == null || effort.isBlank()) {
            return "默认";
        }
        return switch (effort) {
            case "minimal" -> "极简";
            case "low" -> "低";
            case "medium" -> "中";
            case "high" -> "高";
            default -> effort;
        };
    }

    /**
     * 用量统计段（grey notation，缺项优雅省略）：
     * {@code 模型 m · 强度 中 · ↑入 ↓出 · 缓存 c · 上下文 x · }（轮次/工具/耗时由调用方追加）。
     */
    static String usageStats(String model, String effort, Long inputTokens, Long outputTokens,
                             Long cachedTokens, Long contextTokens) {
        List<String> parts = new ArrayList<>();
        if (model != null && !model.isBlank()) {
            parts.add(model);
        }
        parts.add("强度 " + effortLabel(effort));
        if (inputTokens != null) {
            String t = "↑" + formatCount(inputTokens);
            if (outputTokens != null) {
                t += " ↓" + formatCount(outputTokens);
            }
            if (cachedTokens != null && cachedTokens > 0) {
                t += "（缓存 " + formatCount(cachedTokens) + "）";
            }
            parts.add(t);
        } else if (outputTokens != null) {
            parts.add("↓" + formatCount(outputTokens));
        }
        if (contextTokens != null && contextTokens > 0) {
            parts.add("上下文 " + formatCount(contextTokens));
        }
        return String.join(" · ", parts);
    }
}
