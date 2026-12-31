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
 * feishu_stream_card.go 的对齐版。全部纯函数（Map 组装 + Jackson 序列化，禁手拼转义），
 * 供单测快照断言。
 *
 * <p>不可破约束：流式期的<b>每张全卡必带 streaming_config</b>（漏带 = 打字机静默死亡，picoclaw 实证）；
 * streamingLost 降级卡换 update_multi 配置；封卡 config streaming_mode=false。
 *
 * <p>过程面板（2026-12-19 对齐页面 TurnProcess 口径，替代 picoclaw 全量时间线）：思考块与工具
 * 步骤均为<b>单行摘要</b>——思考只上标题行 + 首行预览（推理正文不上卡），工具只上「名 + 人话摘要 +
 * 耗时」（结果块不上卡），连续 ≥3 个工具折叠成一行组摘要；面板文本预算相应收窄（2K→1K→500→0），
 * 全卡不破 30KB 硬限。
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
    /**
     * 刷新卡 answer 快照预算（纯显示层，打字机元素仍收全文，picoclaw 口径）。
     * 整卡刷新会连带重写 answer 元素，故快照截断会覆盖掉打字机已显示的正文：预算过小
     * （曾为 12KB）时，正文一旦跨过该值，每次面板刷新都把可见回答截成「…（内容过长已省略）」，
     * 下一次元素写再补回全量——用户看到的就是正文反复闪断。取 20KB 与封卡口径（24KB）
     * 对齐到同一数量级，同时给面板与 JSON 转义留出约 9KB 余量（硬限 29.5KB）。
     */
    static final int REFRESH_SNAPSHOT_BUDGET = 20 * 1024;
    /** 刷新/封卡全卡 JSON 本地预检上限（飞书硬限 30KB）。 */
    static final int CARD_JSON_BUDGET = 29_500;
    /** 推理轮/工具步骤展示条数上限（单行摘要后元素极轻，条数放宽）。 */
    static final int MAX_REASONING_ROUNDS = 20;
    static final int MAX_TOOL_STEPS = 20;
    /** 面板文本预算（字节）与梯降序列：单行摘要后时间线很小，2K 即够。 */
    static final int PANEL_TEXT_BUDGET = 2000;
    private static final int[] PANEL_BUDGET_LADDER = {PANEL_TEXT_BUDGET, 1000, 500, 0};
    /** 思考首行预览上限（rune，对齐页面 firstLineOf 的 40 字）。 */
    static final int THINK_PREVIEW_RUNES = 40;
    /** 工具行摘要上限（rune，对齐页面 ToolRow 的 80 字预览）。 */
    static final int TOOL_SUMMARY_RUNES = 80;
    /** 连续工具折叠组门槛（对齐页面 TOOL_GROUP_MIN）。 */
    static final int TOOL_GROUP_MIN = 3;

    private static final ObjectMapper JSON = new ObjectMapper();

    /** markdown 图片引用：URL 部分允许一层括号配平（wiki 风格），禁空白防同行多图粘连（picoclaw B5）。 */
    private static final Pattern IMAGE_REF =
            Pattern.compile("!\\[[^\\]]*\\]\\(((?:[^()\\s]|\\([^()\\s]*\\))+)\\)");

    private FeishuCardJson() {
    }

    // ==================== 面板时间线数据（picoclaw 对齐） ====================

    /** 推理轮归档条目：一轮思考完成（工具边界/终态归档）；durationMs=0 表示起点缺失。 */
    record ReasoningRound(String text, long durationMs, int seq) {
    }

    /** 工具步骤（完成态）：result 可空；error 按结果文本前缀启发式判定（SSE 通道无 isError 位）。 */
    record ToolStep(String name, String args, String result, Long durationMs, boolean error, int seq) {
    }

    /**
     * 面板状态快照：streamer 锁内拷出（不可变），构建侧按文本预算梯降重建。
     * runningTool 独立于 tools（时间线尾的运行中条目）。
     */
    record PanelState(List<ReasoningRound> rounds, List<ToolStep> tools, String runningToolName,
                      String runningToolArgs, String curThinking, boolean waitingModel, String confirmNote,
                      String compactionNote, List<String> interjectionNotes, String confirmId) {

        static PanelState empty() {
            return new PanelState(List.of(), List.of(), null, null, "", false, null, null, List.of(), null);
        }

        /** 兼容构造器：无确认 id（confirmId=null → 面板不渲染确认按钮）。 */
        PanelState(List<ReasoningRound> rounds, List<ToolStep> tools, String runningToolName,
                   String runningToolArgs, String curThinking, boolean waitingModel, String confirmNote,
                   String compactionNote, List<String> interjectionNotes) {
            this(rounds, tools, runningToolName, runningToolArgs, curThinking, waitingModel, confirmNote,
                    compactionNote, interjectionNotes, null);
        }

        boolean hasContent() {
            return !rounds.isEmpty() || !tools.isEmpty() || (curThinking != null && !curThinking.isBlank())
                    || runningToolName != null || (confirmNote != null && !confirmNote.isBlank())
                    || (compactionNote != null && !compactionNote.isBlank())
                    || (interjectionNotes != null && !interjectionNotes.isEmpty());
        }
    }

    // ==================== config ====================

    /**
     * 流式配置：飞书原生打字机节奏（print_step 8 字 / print_frequency_ms 50ms ≈ 160 字/秒，
     * 2026-12-08 用户实测 4 字/70ms≈57 字/秒偏慢上调；官方文档未设数值上下限，
     * 客户端 7.20-7.22 忽略自定义参数走平台默认，无解不管）。流式期每张全卡必带
     * （刷新卡/初始卡同源产出，不可能漏）；官方建议流式全程参数不变，故固定为静态常量口径。
     */
    static Map<String, Object> streamingConfig() {
        return streamingConfig(null);
    }

    /**
     * 流式配置（可带会话列表 summary）。
     *
     * <p>summary 是会话列表的预览文案，属可变字段——官方「流式全程参数不变」的约束针对
     * {@code streaming_config}（print_step/print_frequency_ms 等 pacing 参数），不含 summary。
     * 整卡刷新时 config 本就全量下发，故换 summary <b>不需要额外的 settings 调用</b>：
     * 长回合期间会话列表不再恒显示「正在思考…」。
     *
     * @param summary 非空则用作 summary（调用方已截断）；null/空白回退「正在思考…」
     */
    static Map<String, Object> streamingConfig(String summary) {
        Map<String, Object> streaming = new LinkedHashMap<>();
        streaming.put("print_frequency_ms", Map.of("default", 50));
        streaming.put("print_step", Map.of("default", 8));
        streaming.put("print_strategy", "delay");
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("width_mode", "fill");
        config.put("streaming_mode", true);
        config.put("streaming_config", streaming);
        config.put("locales", List.of("zh_cn", "en_us"));
        config.put("summary", summary == null || summary.isBlank()
                ? i18n("正在思考…", "Processing…") : i18n(summary, summary));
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

    /** 面板子行 markdown：notation 小字号（过程区与正文区分层）。 */
    private static Map<String, Object> notationMd(String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tag", "markdown");
        m.put("content", content);
        m.put("text_size", "notation");
        return m;
    }

    /** 时间线标题行：div + 标准图标 + lark_md（图标统一 grey）。 */
    private static Map<String, Object> timelineTitle(String content, String iconToken) {
        Map<String, Object> text = new LinkedHashMap<>();
        text.put("tag", "lark_md");
        text.put("content", content);
        text.put("text_size", "notation");
        Map<String, Object> el = new LinkedHashMap<>();
        el.put("tag", "div");
        el.put("icon", Map.of("tag", "standard_icon", "token", iconToken, "size", "16px 16px", "color", "grey"));
        el.put("text", text);
        return el;
    }

    /** 缩进行（plain_text 灰小字）：工具参数/紧凑结果行。 */
    private static Map<String, Object> indentedPlain(String content) {
        Map<String, Object> text = new LinkedHashMap<>();
        text.put("tag", "plain_text");
        text.put("content", content);
        text.put("text_color", "grey");
        text.put("text_size", "notation");
        Map<String, Object> el = new LinkedHashMap<>();
        el.put("tag", "div");
        el.put("margin", "0px 0px 0px 22px");
        el.put("text", text);
        return el;
    }

    /** 缩进 markdown（lark_md 小字）：推理正文/工具结果块。 */
    private static Map<String, Object> indentedMd(String content) {
        Map<String, Object> text = new LinkedHashMap<>();
        text.put("tag", "lark_md");
        text.put("content", content);
        text.put("text_size", "notation");
        Map<String, Object> el = new LinkedHashMap<>();
        el.put("tag", "div");
        el.put("margin", "0px 0px 0px 22px");
        el.put("text", text);
        return el;
    }

    /** 过程面板：expanded + 统计头 + 结构化子元素（空态占位保骨架）。 */
    private static Map<String, Object> panel(String header, List<Object> children, boolean expanded) {
        List<Object> elements = children.isEmpty() ? List.of(notationMd(" ")) : children;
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
        panel.put("elements", elements);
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

    /** 初始卡：面板占位（默认展开） + 空答案 + loading。 */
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
    static String refreshCard(String phase, String header, PanelState state, String answerSnapshot,
                              boolean streamingLost) {
        return refreshCard(phase, header, state, answerSnapshot, streamingLost, null);
    }

    /**
     * 刷新卡（带会话列表 summary）：{@code summary} 非空则写进 config，让长回合期间的
     * 会话列表预览跟随正文首行，而不是恒为「正在思考…」。
     */
    static String refreshCard(String phase, String header, PanelState state, String answerSnapshot,
                              boolean streamingLost, String summary) {
        return cardWithinSize(budget -> refreshCardBudget(phase, header, state, answerSnapshot,
                streamingLost, summary, budget));
    }

    private static String refreshCardBudget(String phase, String header, PanelState state, String answerSnapshot,
                                            boolean streamingLost, String summary, int panelBudget) {
        List<Object> elements = new ArrayList<>();
        elements.add(panel(header, panelChildren(state, panelBudget), true));
        elements.add(markdownElement(ANSWER_ELEMENT_ID, clamp(answerSnapshot, REFRESH_SNAPSHOT_BUDGET,
                "\n\n…（内容过长已省略，完成后见下文）")));
        elements.add(loadingElement(phase));
        return write(card(streamingLost ? degradedConfig() : streamingConfig(summary), elements));
    }

    /**
     * 封卡：面板折叠 + clamp 后全文 + footer + 关流式 + summary。answer 由调用方先 clamp（余量另行补发）。
     * 无过程内容的纯问答不渲染面板（picoclaw 口径）：答案 + footer 即整卡。
     */
    static String finalCard(String header, PanelState state, String answer, String footer) {
        return cardWithinSize(budget -> finalCardBudget(header, state, answer, footer, budget));
    }

    private static String finalCardBudget(String header, PanelState state, String answer, String footer,
                                          int panelBudget) {
        List<Object> elements = new ArrayList<>();
        if (state.hasContent()) {
            elements.add(panel(header, panelChildren(state, panelBudget), false));
        }
        elements.add(markdownElement(ANSWER_ELEMENT_ID, answer));
        elements.add(notationMd(footer));
        return write(card(sealedConfig(summaryOf(answer)), elements));
    }

    /**
     * 空卡终态卡（撤回失败的兜底）：无面板、无过程行，只有一句占位与 footer。
     * 撤回（deleteMessage）在超时限/已被撤回/权限不足时会失败，此时若不动卡，
     * 消息会永久停在「正在思考…」的流式态——这里用一次整卡改写把它钉成终态。
     */
    static String emptyFinalCard(String footer) {
        List<Object> elements = new ArrayList<>();
        elements.add(markdownElement(ANSWER_ELEMENT_ID, "（本轮没有产出可见回复）"));
        elements.add(notationMd(footer == null ? "" : footer));
        return write(card(sealedConfig("已完成"), elements));
    }

    /** minimal 封卡（final 被拒的兜底）：无面板，answer 由调用方 clamp 到 {@link #MINIMAL_BUDGET}。 */
    static String minimalFinalCard(String answer, String footer) {
        List<Object> elements = new ArrayList<>();
        elements.add(markdownElement(ANSWER_ELEMENT_ID, answer));
        elements.add(notationMd(footer));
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

    // ==================== 面板时间线构建（picoclaw 对齐） ====================

    /**
     * 面板子元素：确认提示 → 折叠提示 → 推理轮/工具步骤按 seq 归并的时间线（思考=标题行+首行预览，
     * 工具=单行摘要，连续 ≥{@link #TOOL_GROUP_MIN} 折叠成组）→ 当前思考轮（▸ 进行中）→ 运行中工具（⏳）
     * → 等待模型行。超条数上限丢最旧并给折叠提示；文本超预算按梯降收缩。
     */
    static List<Object> panelChildren(PanelState state, int textBudget) {
        List<ReasoningRound> rounds = new ArrayList<>(state.rounds());
        List<ToolStep> tools = new ArrayList<>(state.tools());
        int trimmedRounds = 0;
        int trimmedTools = 0;
        if (rounds.size() > MAX_REASONING_ROUNDS) {
            trimmedRounds = rounds.size() - MAX_REASONING_ROUNDS;
            rounds = new ArrayList<>(rounds.subList(trimmedRounds, rounds.size()));
        }
        if (tools.size() > MAX_TOOL_STEPS) {
            trimmedTools = tools.size() - MAX_TOOL_STEPS;
            tools = new ArrayList<>(tools.subList(trimmedTools, tools.size()));
        }
        applyPanelTextBudget(rounds, tools, textBudget);

        List<Object> children = new ArrayList<>();
        if (state.compactionNote() != null && !state.compactionNote().isBlank()) {
            children.add(notationMd("<font color='orange-300'>" + state.compactionNote() + "</font>"));
        }
        if (state.interjectionNotes() != null) {
            for (String note : state.interjectionNotes()) {
                children.add(notationMd("<font color='blue-300'>" + note + "</font>"));
            }
        }
        if (state.confirmNote() != null && !state.confirmNote().isBlank()) {
            children.add(notationMd(state.confirmNote()));
        }
        if (trimmedRounds > 0 || trimmedTools > 0) {
            List<String> parts = new ArrayList<>();
            if (trimmedRounds > 0) {
                parts.add(trimmedRounds + " 轮早期推理");
            }
            if (trimmedTools > 0) {
                parts.add(trimmedTools + " 步早期操作");
            }
            children.add(notationMd("⚡ 已折叠：" + String.join("、", parts)));
        }
        // 时间线归并：seq 由 streamer 全局递增分配（轮在工具调用边界归档，序 = 发生序）
        int ri = 0;
        int ti = 0;
        while (ri < rounds.size() || ti < tools.size()) {
            if (ti >= tools.size() || (ri < rounds.size() && rounds.get(ri).seq() <= tools.get(ti).seq())) {
                ReasoningRound r = rounds.get(ri);
                // 轮次序号按「含被折叠的早期轮」计：ri 是截断后的局部下标，直接 +1 会
                // 让「⚡ 已折叠：N 轮」下方的第一条又标回「第 1 轮推理」
                children.add(reasoningRoundTitle(ri + 1 + trimmedRounds, r.durationMs(), true, r.text()));
                ri++;
            } else {
                // 连续工具段：≥TOOL_GROUP_MIN 折叠成一行组摘要，否则逐条单行
                int gj = ti;
                while (gj < tools.size() && (ri >= rounds.size() || tools.get(gj).seq() < rounds.get(ri).seq())) {
                    gj++;
                }
                if (gj - ti >= TOOL_GROUP_MIN) {
                    children.add(toolGroupSummary(tools.subList(ti, gj)));
                } else {
                    for (int k = ti; k < gj; k++) {
                        children.add(toolStepLine(tools.get(k)));
                    }
                }
                ti = gj;
            }
        }
        String cur = state.curThinking() == null ? "" : state.curThinking().strip();
        if (!cur.isEmpty()) {
            children.add(reasoningRoundTitle(trimmedRounds + rounds.size() + 1, 0, false, cur));
        }
        if (state.runningToolName() != null) {
            children.addAll(runningToolElements(state.runningToolName(), state.runningToolArgs()));
        }
        if (state.waitingModel() && state.runningToolName() == null && cur.isEmpty()) {
            children.add(notationMd("<font color='orange-300'>**⏳ 等待模型继续…**</font>"));
        }
        if (children.isEmpty()) {
            children.add(notationMd(" "));
        }
        return children;
    }

    /** 推理轮标题行（单行摘要）：完成 ✓ 绿 + 耗时 + 首行预览；进行中 ▸ 橙（无耗时）。 */
    static Map<String, Object> reasoningRoundTitle(int index, long durationMs, boolean finalized, String text) {
        String color = finalized ? "green" : "orange-300";
        String symbol = finalized ? "✓" : "▸";
        String title = "第 " + index + " 轮推理";
        if (finalized && durationMs > 0) {
            title += " · " + elapsedLabel(durationMs);
        }
        String preview = firstLineOf(text);
        String content = "<font color='" + color + "'>**" + symbol + " " + title + "**</font>"
                + (preview.isEmpty() ? "" : " <font color='grey'>" + preview + "</font>");
        return timelineTitle(content, "robot-add_outlined");
    }

    /** 思考首行预览（对齐页面 firstLineOf）：首个非空行，超 40 字省略。 */
    static String firstLineOf(String text) {
        if (text == null) {
            return "";
        }
        for (String line : text.split("\n")) {
            String t = line.strip();
            if (!t.isEmpty()) {
                return capRunes(t, THINK_PREVIEW_RUNES);
            }
        }
        return "";
    }

    /** 工具单行摘要（对齐页面 ToolRow 收起态）：✓/✕ + 等宽名 + 人话摘要 + 耗时。 */
    static Map<String, Object> toolStepLine(ToolStep step) {
        String color = step.error() ? "red" : "green";
        String symbol = step.error() ? "✕" : "✓";
        String summary = step.error() ? firstLineOf(step.result()) : toolSummary(step.args());
        String content = "<font color='" + color + "'>**" + symbol + " " + monoToolName(step.name()) + "**</font>"
                + (summary.isEmpty() ? "" : " <font color='grey'>" + summary + "</font>");
        if (step.durationMs() != null && step.durationMs() > 0) {
            content += " <font color='grey'>· " + elapsedLabel(step.durationMs()) + "</font>";
        }
        return timelineTitle(content, "tool_02");
    }

    /** 工具参数人话摘要（对齐页面 summarizeToolCall 口径的简化版）：空白折叠 + rune 截断。 */
    static String toolSummary(String args) {
        if (args == null || args.isBlank()) {
            return "";
        }
        return capRunes(args.replaceAll("\\s+", " ").trim(), TOOL_SUMMARY_RUNES);
    }

    /** 工具折叠组（对齐页面 ToolGroup）：一行「名 ×次数 · … · N 次调用 · 总耗时」。 */
    static Map<String, Object> toolGroupSummary(List<ToolStep> group) {
        Map<String, Integer> byName = new LinkedHashMap<>();
        long totalMs = 0;
        for (ToolStep t : group) {
            byName.merge(t.name() == null ? "tool" : t.name(), 1, Integer::sum);
            if (t.durationMs() != null) {
                totalMs += t.durationMs();
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> e : byName.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append(" · ");
            }
            sb.append(e.getKey()).append(e.getValue() > 1 ? " ×" + e.getValue() : "");
        }
        String content = "<font color='grey'>🔧 " + sb + " · " + group.size() + " 次调用"
                + (totalMs > 0 ? " · " + elapsedLabel(totalMs) : "") + "</font>";
        return timelineTitle(content, "tool_02");
    }

    /** 运行中工具：橙 ⏳ 单行（名 + 参数摘要）。 */
    static List<Object> runningToolElements(String name, String args) {
        List<Object> out = new ArrayList<>();
        String summary = toolSummary(args);
        out.add(timelineTitle("<font color='orange-300'>**⏳ " + monoToolName(name) + "（运行中）**</font>"
                + (summary.isEmpty() ? "" : " <font color='grey'>" + summary + "</font>"), "tool_02"));
        return out;
    }

    /**
     * 面板文本预算：单行摘要后时间线本身很小（预览 ≤40 字/轮、摘要 ≤80 字/步），预算按
     * <b>实际渲染字节</b>计（预览+摘要），超限先把最旧条目的预览/摘要压为「…」，再清空。
     * 入参列表就地改写（调用方传拷贝）。
     */
    static void applyPanelTextBudget(List<ReasoningRound> rounds, List<ToolStep> tools, int budget) {
        if (renderedBytes(rounds, tools) <= budget) {
            return;
        }
        String stub = "…";
        for (int i = 0; i < rounds.size() && renderedBytes(rounds, tools) > budget; i++) {
            ReasoningRound r = rounds.get(i);
            rounds.set(i, new ReasoningRound(stub, r.durationMs(), r.seq()));
        }
        for (int i = 0; i < tools.size() && renderedBytes(rounds, tools) > budget; i++) {
            ToolStep t = tools.get(i);
            tools.set(i, new ToolStep(t.name(), stub, t.result(), t.durationMs(), t.error(), t.seq()));
        }
        for (int i = 0; i < rounds.size() && renderedBytes(rounds, tools) > budget; i++) {
            ReasoningRound r = rounds.get(i);
            rounds.set(i, new ReasoningRound("", r.durationMs(), r.seq()));
        }
    }

    /** 实际渲染字节：思考只算首行预览，工具只算参数摘要（结果不上卡不计）。 */
    private static int renderedBytes(List<ReasoningRound> rounds, List<ToolStep> tools) {
        int total = 0;
        for (ReasoningRound r : rounds) {
            total += bytes(firstLineOf(r.text()));
        }
        for (ToolStep t : tools) {
            total += bytes(toolSummary(t.args()));
        }
        return total;
    }

    /** 预算梯降构建：2K→1K→500→0，取首份 ≤29.5KB 的卡 JSON（飞书 30KB 硬限）。 */
    private static String cardWithinSize(java.util.function.IntFunction<String> builder) {
        String fallback = null;
        for (int budget : PANEL_BUDGET_LADDER) {
            String json = builder.apply(budget);
            fallback = json;
            if (json.getBytes(StandardCharsets.UTF_8).length <= CARD_JSON_BUDGET) {
                return json;
            }
        }
        return fallback;
    }

    // ==================== 纯文本加工 ====================

    /** 工具名内联代码化（等宽渲染；name 内反引号换 ' 防串味）。 */
    static String monoToolName(String name) {
        String mono = name == null ? "tool" : name.replace("`", "'");
        return "`" + mono + "`";
    }

    /**
     * 工具失败判定（前缀启发式）：ShellTools「执行失败：」/ MCP guard「【工具调用失败】」；
     * 观察者通道无 isError 位（SSE tool_result 亦然），其余按成功渲染。
     */
    static boolean looksLikeToolError(String result) {
        if (result == null) {
            return false;
        }
        String t = result.stripLeading();
        return t.startsWith("执行失败") || t.startsWith("【工具调用失败】");
    }

    /** 时间线耗时（picoclaw formatFeishuElapsed 口径）：<1s「900ms」，<60s「0.9s」，≥60s「1m5s」。 */
    static String elapsedLabel(long ms) {
        if (ms < 1000) {
            return ms + "ms";
        }
        if (ms < 60_000) {
            return String.format("%.1fs", ms / 1000.0);
        }
        return ms / 60_000 + "m" + ms / 1000 % 60 + "s";
    }

    private static int bytes(String s) {
        return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length;
    }

    /** rune 上限截断（超出补 …）。 */
    private static String capRunes(String s, int max) {
        if (s.codePointCount(0, s.length()) <= max) {
            return s;
        }
        return cutRunes(s, Math.max(0, max - 1)) + "…";
    }

    /** rune 安全切前 max 个码点（不劈代理对）。 */
    private static String cutRunes(String s, int max) {
        int runes = s.codePointCount(0, s.length());
        if (max >= runes) {
            return s;
        }
        return s.substring(0, s.offsetByCodePoints(0, max));
    }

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

    /** 面板统计头：🧠 Agent 过程 · N 轮 · M 次工具 · 耗时。 */
    static String panelHeader(int rounds, int tools, long elapsedMs) {
        StringBuilder sb = new StringBuilder("🧠 Agent 过程");
        if (rounds > 0) {
            sb.append(" · ").append(rounds).append(" 轮");
        }
        if (tools > 0) {
            sb.append(" · ").append(tools).append(" 次工具");
        }
        if (elapsedMs >= 1000) {
            sb.append(" · ").append(durationLabel(elapsedMs));
        }
        return sb.toString();
    }

    /** 耗时标签（面板头/封卡 footer）：<60s 记「17s」，≥60s 记「1m05s」；负数按 0 处理。 */
    static String durationLabel(long elapsedMs) {
        long sec = Math.max(0, elapsedMs / 1000);
        if (sec >= 60) {
            return (sec / 60) + "m" + String.format("%02ds", sec % 60);
        }
        return sec + "s";
    }

    // ==================== 用量统计（封卡 footer，PLAN 修订：模型/强度/token/上下文/缓存上卡） ====================

    /** token 计数格式化：K/M/G 分级（<10K 原样；1M 显示 1M），对齐工程惯例（0.2 万=2K 风格弃用）。 */
    static String formatCount(long n) {
        if (n < 10_000) {
            return String.valueOf(n);
        }
        double g = n / 1_000_000_000.0;
        if (g >= 1) {
            return trimZero(g) + "G";
        }
        double m = n / 1_000_000.0;
        if (m >= 1) {
            return trimZero(m) + "M";
        }
        return trimZero(n / 1000.0) + "K";
    }

    /** 整值去小数点（1.0M → 1M），非整保留一位小数（34K/12.6K）。 */
    private static String trimZero(double v) {
        return v == Math.floor(v) ? String.valueOf((long) v) : String.format("%.1f", v);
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
                             Long cachedTokens, Long contextTokens, Long contextWindow) {
        List<String> parts = new ArrayList<>();
        if (model != null && !model.isBlank()) {
            parts.add("<font color='blue-300'>" + model + "</font>");
        }
        parts.add("<font color='grey'>强度 " + effortLabel(effort) + "</font>");
        if (inputTokens != null) {
            String t = "↑" + formatCount(inputTokens);
            if (outputTokens != null) {
                t += " ↓" + formatCount(outputTokens);
            }
            // inputTokens 需 > 0：部分网关首跳返回 0，除以 0 得 Infinity，Math.round 溢出成
            // Long.MAX_VALUE，卡面会出现「缓存 9223372036854775807%」
            if (cachedTokens != null && cachedTokens > 0 && inputTokens > 0) {
                // 缓存命中比例 = 省钱程度，绿色点亮（与「✓ 已完成」同正面语义族）
                long pct = Math.round(cachedTokens * 100.0 / inputTokens);
                t += "（<font color='green'>缓存 " + pct + "%</font>）";
            }
            parts.add("<font color='grey'>" + t + "</font>");
        } else if (outputTokens != null) {
            parts.add("<font color='grey'>↓" + formatCount(outputTokens) + "</font>");
        }
        if (contextTokens != null && contextTokens > 0) {
            // 「用量/总窗口」：总窗口缺省时退回只显示用量
            String ctx = "上下文 " + formatCount(contextTokens)
                    + (contextWindow != null && contextWindow > 0 ? "/" + formatCount(contextWindow) : "");
            parts.add("<font color='grey'>" + ctx + "</font>");
        }
        return String.join(" <font color='grey'>·</font> ", parts);
    }

    /**
     * 封卡完成态 footer：绿色「✓ 已完成」+ 灰色细节段。细节段 = 用量统计（模型 · 强度 · ↑↓token · 上下文），
     * 轮次（>1 才显示）与工具数（>0 才显示）作为多步任务的徽记补齐，最后恒带耗时。
     * 单轮无工具的普通回复不再出现「1 轮 · 0 次工具」这类噪音，多步任务自动亮出 ⟳/🔧 徽记。
     */
    static String completedFooter(String model, String effort, Long inputTokens, Long outputTokens,
                                  Long cachedTokens, Long contextTokens, Long contextWindow,
                                  int rounds, int tools, long elapsedMs) {
        // 分段各自上色（蓝=配置 / 绿=缓存与完成 / 橙=工作量徽记 / 灰=数字），不再整体灰包裹
        StringBuilder detail = new StringBuilder(usageStats(model, effort, inputTokens, outputTokens,
                cachedTokens, contextTokens, contextWindow));
        if (rounds > 1) {
            detail.append(" <font color='grey'>·</font> <font color='orange-300'>⟳ ")
                    .append(rounds).append(" 轮</font>");
        }
        if (tools > 0) {
            detail.append(" <font color='grey'>·</font> <font color='orange-300'>🔧 ")
                    .append(tools).append(" 次工具</font>");
        }
        detail.append(" <font color='grey'>· ⏱ ").append(durationLabel(elapsedMs)).append("</font>");
        return "<font color='green'>✓ 已完成</font> " + detail;
    }
}
