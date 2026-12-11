package top.dddpeter.himate.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.SessionMetaStore;

/**
 * Agent 参数运行时设置（PLAN-MEDIA-UI R3）：设置 → 运行环境的「Agent 参数」分组。
 *
 * <p>四档温度（chat/research/docqa/classify）+ 研究搜索预算，存 SQLite {@code app_config}，
 * yml/env（{@code agent.profiles.*.temperature}、{@code agent.research.max-searches}）
 * 只作首次默认值。改完下一轮对话/下一轮研究即生效：
 * {@link AiConfig#temperatureOf} 与 {@code GuardedSearchTool} 每次构建请求时读取。
 */
@Component
public class AgentTuningSettings {

    private static final Logger log = LoggerFactory.getLogger(AgentTuningSettings.class);

    public static final String KEY_TEMP_CHAT = "agent.profile.temperature.chat";
    public static final String KEY_TEMP_RESEARCH = "agent.profile.temperature.research";
    public static final String KEY_TEMP_DOCQA = "agent.profile.temperature.docqa";
    public static final String KEY_TEMP_CLASSIFY = "agent.profile.temperature.classify";
    /** 意图分类轻量模型档案 id（db 键；空 = 走 default 档案——治 60k prefill 拖慢首 token）。 */
    public static final String KEY_CLASSIFY_PROFILE_ID = "agent.classify.profile-id";
    public static final String KEY_RESEARCH_MAX_SEARCHES = "agent.research.max-searches";
    public static final String KEY_TOOL_CHAT_ROUND_TRIPS = "agent.tool.chat-round-trips";
    public static final String KEY_TOOL_RESEARCH_ROUND_TRIPS = "agent.tool.research-round-trips";
    public static final String KEY_TOOL_AUTO_RESUME = "agent.tool.auto-resume";
    /**
     * 默认推理强度（db 键）。会话级选择优先于此值；db 无记录（出厂/全新实例）兜底 low，
     * 显式清除（空串记录）才是「不设置走上游默认」。
     */
    public static final String KEY_DEFAULT_REASONING_EFFORT = "agent.default.reasoning-effort";
    /** 意图分类器推理强度（db 键；空 = 不设置，走模型默认）。分类只需一个意图标签，不需思考链。 */
    public static final String KEY_CLASSIFY_REASONING_EFFORT = "agent.classify.reasoning-effort";
    /** 输出循环防护开关（db 键）：纯推理打转（单响应内同段重复）触发收尾式中断，默认开。 */
    public static final String KEY_LOOP_GUARD_ENABLED = "agent.loop-guard.enabled";

    private final SessionMetaStore store;
    /** yml/env 首次默认值（profile → temperature）。 */
    private final java.util.Map<String, Double> envTemperatures = new java.util.HashMap<>();
    private final int envResearchMaxSearches;
    private final int envChatRoundTrips;
    private final int envResearchRoundTrips;
    private final boolean envAutoResume;
    /** yml/env 首次默认：输出循环防护（收尾式中断）开关。 */
    private final boolean envLoopGuard;

    /** db 期望值；null = 界面从未设置。volatile：保存线程写、请求线程读。 */
    private volatile Double tempChat;
    private volatile Double tempResearch;
    private volatile Double tempDocqa;
    private volatile Double tempClassify;
    private volatile Integer researchMaxSearches;
    private volatile Integer chatRoundTrips;
    private volatile Integer researchRoundTrips;
    private volatile Boolean autoResume;
    /** db 值；null = 未设置，走 env 默认。volatile：设置页写、回合回调线程读。 */
    private volatile Boolean loopGuard;

    public AgentTuningSettings(SessionMetaStore store,
                               @Value("${agent.profiles.chat.temperature:0.5}") double envChat,
                               @Value("${agent.profiles.research.temperature:0.2}") double envResearch,
                               @Value("${agent.profiles.docqa.temperature:0.2}") double envDocqa,
                               @Value("${agent.profiles.classify.temperature:0.0}") double envClassify,
                               @Value("${agent.research.max-searches:8}") int envMaxSearches,
                               @Value("${agent.tool.chat-round-trips:200}") int envChatRoundTrips,
                               @Value("${agent.tool.research-round-trips:300}") int envResearchRoundTrips,
                               @Value("${agent.tool.auto-resume:true}") boolean envAutoResume,
                               @Value("${agent.loop-guard.enabled:true}") boolean envLoopGuard) {
        // 构造器初始化 db 现值（启动时读一次；设置页保存经 saveClassifyProfileId 同步内存）
        this.classifyProfileId = normalizeProfileId(store.getConfig(KEY_CLASSIFY_PROFILE_ID));
        this.store = store;
        this.envTemperatures.put("chat", envChat);
        this.envTemperatures.put("research", envResearch);
        this.envTemperatures.put("docqa", envDocqa);
        this.envTemperatures.put("classify", envClassify);
        this.envResearchMaxSearches = envMaxSearches;
        this.envChatRoundTrips = envChatRoundTrips;
        this.envResearchRoundTrips = envResearchRoundTrips;
        this.envAutoResume = envAutoResume;
        this.envLoopGuard = envLoopGuard;
        this.tempChat = parseDouble(store.getConfig(KEY_TEMP_CHAT), 0.0, 2.0);
        this.tempResearch = parseDouble(store.getConfig(KEY_TEMP_RESEARCH), 0.0, 2.0);
        this.tempDocqa = parseDouble(store.getConfig(KEY_TEMP_DOCQA), 0.0, 2.0);
        this.tempClassify = parseDouble(store.getConfig(KEY_TEMP_CLASSIFY), 0.0, 2.0);
        this.researchMaxSearches = parseInt(store.getConfig(KEY_RESEARCH_MAX_SEARCHES), 1, 50);
        this.chatRoundTrips = parseInt(store.getConfig(KEY_TOOL_CHAT_ROUND_TRIPS), 1, 999);
        this.researchRoundTrips = parseInt(store.getConfig(KEY_TOOL_RESEARCH_ROUND_TRIPS), 1, 999);
        String rawAutoResume = store.getConfig(KEY_TOOL_AUTO_RESUME);
        this.autoResume = rawAutoResume == null || rawAutoResume.isBlank() ? null
                : Boolean.parseBoolean(rawAutoResume.strip());
        String rawLoopGuard = store.getConfig(KEY_LOOP_GUARD_ENABLED);
        this.loopGuard = rawLoopGuard == null || rawLoopGuard.isBlank() ? null
                : Boolean.parseBoolean(rawLoopGuard.strip());
        String rawEffort = store.getConfig(KEY_DEFAULT_REASONING_EFFORT);
        if (rawEffort == null) {
            // 出厂兜底：db 无记录（全新实例）默认 low；显式清除落空串记录，重启后不会被兜底覆盖
            this.defaultReasoningEffort = "low";
        } else {
            this.defaultReasoningEffort = rawEffort.isBlank() ? null
                    : top.dddpeter.himate.llm.ReasoningEffort.sanitize(rawEffort);
        }
        String rawClassifyEffort = store.getConfig(KEY_CLASSIFY_REASONING_EFFORT);
        this.classifyReasoningEffort = rawClassifyEffort == null || rawClassifyEffort.isBlank() ? null
                : top.dddpeter.himate.llm.ReasoningEffort.sanitize(rawClassifyEffort);
        log.info("Agent 参数: 温度 chat={} research={} docqa={} classify={} 研究预算={} 轮数 chat={} research={}"
                + "自动续跑={}（db 优先，env 兜底）",
                temperatureOf("chat"), temperatureOf("research"), temperatureOf("docqa"),
                temperatureOf("classify"), researchMaxSearchesOrDefault(),
                roundTripsFor("chat"), roundTripsFor("research"), autoResumeEnabled());
    }

    /** 按链路读温度（chat/research/docqa/classify；未知档回退 chat 值）。 */
    public double temperatureOf(String profile) {
        Double v = switch (profile == null ? "" : profile) {
            case "chat" -> tempChat;
            case "research" -> tempResearch;
            case "docqa" -> tempDocqa;
            case "classify" -> tempClassify;
            default -> null;
        };
        if (v != null) {
            return v;
        }
        return envTemperatures.getOrDefault(profile, 0.5);
    }

    /** 各档是否在 db 中设置过（来源标注用）。 */
    public boolean dbTemperatureSet(String profile) {
        return switch (profile == null ? "" : profile) {
            case "chat" -> tempChat != null;
            case "research" -> tempResearch != null;
            case "docqa" -> tempDocqa != null;
            case "classify" -> tempClassify != null;
            default -> false;
        };
    }

    /** 研究搜索预算（每会话上限）。 */
    public int researchMaxSearchesOrDefault() {
        Integer v = researchMaxSearches;
        return v != null ? v : envResearchMaxSearches;
    }

    public boolean dbResearchMaxSearchesSet() {
        return researchMaxSearches != null;
    }

    /** 保存某档温度（0.0-2.0；非法值抛 IllegalArgumentException）。先落库后改内存，落库失败内存保持旧值。 */
    public void saveTemperature(String profile, double value) {
        if (value < 0.0 || value > 2.0) {
            throw new IllegalArgumentException("温度须为 0.0-2.0");
        }
        String key = switch (profile == null ? "" : profile) {
            case "chat" -> KEY_TEMP_CHAT;
            case "research" -> KEY_TEMP_RESEARCH;
            case "docqa" -> KEY_TEMP_DOCQA;
            case "classify" -> KEY_TEMP_CLASSIFY;
            default -> throw new IllegalArgumentException("未知温度档：" + profile);
        };
        persist(key, String.valueOf(value));
        String p = profile == null ? "" : profile;
        if ("chat".equals(p)) {
            tempChat = value;
        } else if ("research".equals(p)) {
            tempResearch = value;
        } else if ("docqa".equals(p)) {
            tempDocqa = value;
        } else if ("classify".equals(p)) {
            tempClassify = value;
        }
    }

    /** 保存研究搜索预算（1-50）。先落库后改内存。 */
    public void saveResearchMaxSearches(int value) {
        if (value < 1 || value > 50) {
            throw new IllegalArgumentException("研究预算须为 1-50 的整数");
        }
        persist(KEY_RESEARCH_MAX_SEARCHES, String.valueOf(value));
        researchMaxSearches = value;
    }

    // ==================== 工具轮数预算 + 自动续跑（PLAN-LONG-TASK） ====================

    /**
     * 按链路取工具轮数预算（chat/research；其他值按 chat）。
     * 这是 assistant 构建期参数——改值后需 {@code AssistantRegistry.invalidateAllProfiles()}
     * 才对缓存的 assistant 生效；温度/搜索预算类是请求期读取，无此要求。
     */
    public int roundTripsFor(String family) {
        if ("research".equalsIgnoreCase(family)) {
            Integer v = researchRoundTrips;
            return v != null ? v : envResearchRoundTrips;
        }
        Integer v = chatRoundTrips;
        return v != null ? v : envChatRoundTrips;
    }

    public boolean dbRoundTripsSet(String family) {
        return "research".equalsIgnoreCase(family) ? researchRoundTrips != null : chatRoundTrips != null;
    }

    /** 预算耗尽后是否自动补发「继续」分段续跑（前端行为开关）。 */
    public boolean autoResumeEnabled() {
        Boolean v = autoResume;
        return v != null ? v : envAutoResume;
    }

    public boolean dbAutoResumeSet() {
        return autoResume != null;
    }

    /** 输出循环防护（收尾式中断）是否开启：默认开。回合开启时读取，改后下一回合生效。 */
    public boolean loopGuardEnabled() {
        Boolean v = loopGuard;
        return v != null ? v : envLoopGuard;
    }

    public boolean dbLoopGuardSet() {
        return loopGuard != null;
    }

    /** 保存输出循环防护开关。先落库后改内存。 */
    public void saveLoopGuardEnabled(boolean value) {
        persist(KEY_LOOP_GUARD_ENABLED, String.valueOf(value));
        loopGuard = value;
    }

    /** 意图分类模型档案 id（db 可配；null/空 = default 档案）。volatile：设置页写、分类线程读。 */
    private volatile String classifyProfileId;

    /** 默认推理强度（db 可配；无记录出厂兜底 low，显式清除=null 不设置）。volatile：设置页写、请求线程读。 */
    private volatile String defaultReasoningEffort;

    /** 意图分类器推理强度（db 可配；null/空 = 不设置）。volatile：设置页写、分类器构建时读。 */
    private volatile String classifyReasoningEffort;

    /**
     * 默认推理强度（全局兜底）：会话级未显式选择时用它；空串 = 不设置，走上游默认；
     * db 无记录时出厂兜底 low（见构造器）。
     *
     * <p>实测依据（3425 网关 group/never-stuck，同一 prompt）：unset 105 reasoning_tokens、
     * minimal 21、low 18、high 63、medium 114——medium 比不设更费，low/minimal 才真省。
     */
    public String defaultReasoningEffortOrEmpty() {
        String v = defaultReasoningEffort;
        return v != null && !v.isBlank() ? v : "";
    }

    /** 保存默认推理强度（空串=显式清除落空串记录，不回落出厂兜底；非法档位抛 IllegalArgumentException）。先落库后改内存。 */
    public void saveDefaultReasoningEffort(String value) {
        String v = value == null ? "" : value.strip();
        if (!v.isEmpty() && !top.dddpeter.himate.llm.ReasoningEffort.isAllowed(v)) {
            throw new IllegalArgumentException("推理强度档位非法：" + v);
        }
        persist(KEY_DEFAULT_REASONING_EFFORT, v);
        defaultReasoningEffort = v.isEmpty() ? null : v;
    }

    /**
     * 意图分类器推理强度：分类只需输出一个意图标签，不需要思考链。
     *
     * <p>实测（3425 网关 group/never-stuck，同一 prompt）：unset 105 reasoning_tokens、
     * none 57、low 6、minimal 22、medium 114——medium 比不设更费。空串 = 不设置。
     */
    public String classifyReasoningEffortOrEmpty() {
        String v = classifyReasoningEffort;
        return v != null && !v.isBlank() ? v : "";
    }

    /** 保存意图分类器推理强度（空串=清除回不设置；非法档位抛 IllegalArgumentException）。 */
    public void saveClassifyReasoningEffort(String value) {
        String v = value == null ? "" : value.strip().toLowerCase();
        if (!v.isEmpty() && !top.dddpeter.himate.llm.ReasoningEffort.isAllowed(v)) {
            throw new IllegalArgumentException("推理强度档位非法：" + v);
        }
        persist(KEY_CLASSIFY_REASONING_EFFORT, v);
        classifyReasoningEffort = v.isEmpty() ? null : v;
    }

    public String classifyProfileIdOrDefault() {
        String v = classifyProfileId;
        return v != null && !v.isBlank() ? v : "";
    }

    /** 保存意图分类模型档案 id（空串=清除，回退 default 档案）。 */
    public void saveClassifyProfileId(String value) {
        String v = value == null ? "" : value.strip();
        if (v.isEmpty()) {
            persist(KEY_CLASSIFY_PROFILE_ID, "");
            classifyProfileId = null;
            return;
        }
        persist(KEY_CLASSIFY_PROFILE_ID, v);
        classifyProfileId = v;
    }

    /** 保存某链路的工具轮数预算（1-999，配合自动续跑分段=实质不设限，仍留兜底防无限循环）。先落库后改内存。改后调用方需 invalidateAllProfiles。 */
    public void saveRoundTrips(String family, int value) {
        if (value < 1 || value > 999) {
            throw new IllegalArgumentException("工具轮数预算须为 1-999 的整数");
        }
        if ("research".equalsIgnoreCase(family)) {
            persist(KEY_TOOL_RESEARCH_ROUND_TRIPS, String.valueOf(value));
            researchRoundTrips = value;
            return;
        }
        if ("chat".equalsIgnoreCase(family)) {
            persist(KEY_TOOL_CHAT_ROUND_TRIPS, String.valueOf(value));
            chatRoundTrips = value;
            return;
        }
        throw new IllegalArgumentException("未知链路：" + family);
    }

    /** 保存自动续跑开关。先落库后改内存。 */
    public void saveAutoResume(boolean value) {
        persist(KEY_TOOL_AUTO_RESUME, String.valueOf(value));
        autoResume = value;
    }

    private void persist(String key, String value) {
        store.putConfig(key, value);
        log.info("Agent 参数已保存: {}={}（下一轮对话/研究生效）", key, value);
    }

    /** db 值归一：null/空白 → null（未设置）。 */
    private static String normalizeProfileId(String raw) {
        return raw == null || raw.isBlank() ? null : raw.strip();
    }

    /** 解析 db 值并按保存同款范围钳制：越界（手改库/旧版本写入）视为未设置，回退 env 默认。 */
    private static Double parseDouble(String raw, double min, double max) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            double v = Double.parseDouble(raw.strip());
            return v >= min && v <= max ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer parseInt(String raw, int min, int max) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            int v = Integer.parseInt(raw.strip());
            return v >= min && v <= max ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
