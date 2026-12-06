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
    public static final String KEY_RESEARCH_MAX_SEARCHES = "agent.research.max-searches";
    public static final String KEY_TOOL_CHAT_ROUND_TRIPS = "agent.tool.chat-round-trips";
    public static final String KEY_TOOL_RESEARCH_ROUND_TRIPS = "agent.tool.research-round-trips";
    public static final String KEY_TOOL_AUTO_RESUME = "agent.tool.auto-resume";

    private final SessionMetaStore store;
    /** yml/env 首次默认值（profile → temperature）。 */
    private final java.util.Map<String, Double> envTemperatures = new java.util.HashMap<>();
    private final int envResearchMaxSearches;
    private final int envChatRoundTrips;
    private final int envResearchRoundTrips;
    private final boolean envAutoResume;

    /** db 期望值；null = 界面从未设置。volatile：保存线程写、请求线程读。 */
    private volatile Double tempChat;
    private volatile Double tempResearch;
    private volatile Double tempDocqa;
    private volatile Double tempClassify;
    private volatile Integer researchMaxSearches;
    private volatile Integer chatRoundTrips;
    private volatile Integer researchRoundTrips;
    private volatile Boolean autoResume;

    public AgentTuningSettings(SessionMetaStore store,
                               @Value("${agent.profiles.chat.temperature:0.5}") double envChat,
                               @Value("${agent.profiles.research.temperature:0.2}") double envResearch,
                               @Value("${agent.profiles.docqa.temperature:0.2}") double envDocqa,
                               @Value("${agent.profiles.classify.temperature:0.0}") double envClassify,
                               @Value("${agent.research.max-searches:8}") int envMaxSearches,
                               @Value("${agent.tool.chat-round-trips:15}") int envChatRoundTrips,
                               @Value("${agent.tool.research-round-trips:25}") int envResearchRoundTrips,
                               @Value("${agent.tool.auto-resume:false}") boolean envAutoResume) {
        this.store = store;
        this.envTemperatures.put("chat", envChat);
        this.envTemperatures.put("research", envResearch);
        this.envTemperatures.put("docqa", envDocqa);
        this.envTemperatures.put("classify", envClassify);
        this.envResearchMaxSearches = envMaxSearches;
        this.envChatRoundTrips = envChatRoundTrips;
        this.envResearchRoundTrips = envResearchRoundTrips;
        this.envAutoResume = envAutoResume;
        this.tempChat = parseDouble(store.getConfig(KEY_TEMP_CHAT));
        this.tempResearch = parseDouble(store.getConfig(KEY_TEMP_RESEARCH));
        this.tempDocqa = parseDouble(store.getConfig(KEY_TEMP_DOCQA));
        this.tempClassify = parseDouble(store.getConfig(KEY_TEMP_CLASSIFY));
        this.researchMaxSearches = parseInt(store.getConfig(KEY_RESEARCH_MAX_SEARCHES));
        this.chatRoundTrips = parseInt(store.getConfig(KEY_TOOL_CHAT_ROUND_TRIPS));
        this.researchRoundTrips = parseInt(store.getConfig(KEY_TOOL_RESEARCH_ROUND_TRIPS));
        String rawAutoResume = store.getConfig(KEY_TOOL_AUTO_RESUME);
        this.autoResume = rawAutoResume == null || rawAutoResume.isBlank() ? null : Boolean.parseBoolean(rawAutoResume.strip());
        log.info("Agent 参数: 温度 chat={} research={} docqa={} classify={} 研究预算={} 轮数 chat={} research={} 自动续跑={}（db 优先，env 兜底）",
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

    /** 保存某档温度（0.0-2.0；非法值抛 IllegalArgumentException）。 */
    public void saveTemperature(String profile, double value) {
        if (value < 0.0 || value > 2.0) {
            throw new IllegalArgumentException("温度须为 0.0-2.0");
        }
        String key = switch (profile == null ? "" : profile) {
            case "chat" -> {
                tempChat = value;
                yield KEY_TEMP_CHAT;
            }
            case "research" -> {
                tempResearch = value;
                yield KEY_TEMP_RESEARCH;
            }
            case "docqa" -> {
                tempDocqa = value;
                yield KEY_TEMP_DOCQA;
            }
            case "classify" -> {
                tempClassify = value;
                yield KEY_TEMP_CLASSIFY;
            }
            default -> throw new IllegalArgumentException("未知温度档：" + profile);
        };
        persist(key, String.valueOf(value));
    }

    /** 保存研究搜索预算（1-50）。 */
    public void saveResearchMaxSearches(int value) {
        if (value < 1 || value > 50) {
            throw new IllegalArgumentException("研究预算须为 1-50 的整数");
        }
        researchMaxSearches = value;
        persist(KEY_RESEARCH_MAX_SEARCHES, String.valueOf(value));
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

    /** 保存某链路的工具轮数预算（1-100）。改后调用方需 invalidateAllProfiles。 */
    public void saveRoundTrips(String family, int value) {
        if (value < 1 || value > 100) {
            throw new IllegalArgumentException("工具轮数预算须为 1-100 的整数");
        }
        if ("research".equalsIgnoreCase(family)) {
            researchRoundTrips = value;
            persist(KEY_TOOL_RESEARCH_ROUND_TRIPS, String.valueOf(value));
            return;
        }
        if ("chat".equalsIgnoreCase(family)) {
            chatRoundTrips = value;
            persist(KEY_TOOL_CHAT_ROUND_TRIPS, String.valueOf(value));
            return;
        }
        throw new IllegalArgumentException("未知链路：" + family);
    }

    /** 保存自动续跑开关。 */
    public void saveAutoResume(boolean value) {
        autoResume = value;
        persist(KEY_TOOL_AUTO_RESUME, String.valueOf(value));
    }

    private void persist(String key, String value) {
        store.putConfig(key, value);
        log.info("Agent 参数已保存: {}={}（下一轮对话/研究生效）", key, value);
    }

    private static Double parseDouble(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Double.parseDouble(raw.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer parseInt(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(raw.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
