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

    private final SessionMetaStore store;
    /** yml/env 首次默认值（profile → temperature）。 */
    private final java.util.Map<String, Double> envTemperatures = new java.util.HashMap<>();
    private final int envResearchMaxSearches;

    /** db 期望值；null = 界面从未设置。volatile：保存线程写、请求线程读。 */
    private volatile Double tempChat;
    private volatile Double tempResearch;
    private volatile Double tempDocqa;
    private volatile Double tempClassify;
    private volatile Integer researchMaxSearches;

    public AgentTuningSettings(SessionMetaStore store,
                               @Value("${agent.profiles.chat.temperature:0.5}") double envChat,
                               @Value("${agent.profiles.research.temperature:0.2}") double envResearch,
                               @Value("${agent.profiles.docqa.temperature:0.2}") double envDocqa,
                               @Value("${agent.profiles.classify.temperature:0.0}") double envClassify,
                               @Value("${agent.research.max-searches:8}") int envMaxSearches) {
        this.store = store;
        this.envTemperatures.put("chat", envChat);
        this.envTemperatures.put("research", envResearch);
        this.envTemperatures.put("docqa", envDocqa);
        this.envTemperatures.put("classify", envClassify);
        this.envResearchMaxSearches = envMaxSearches;
        this.tempChat = parseDouble(store.getConfig(KEY_TEMP_CHAT));
        this.tempResearch = parseDouble(store.getConfig(KEY_TEMP_RESEARCH));
        this.tempDocqa = parseDouble(store.getConfig(KEY_TEMP_DOCQA));
        this.tempClassify = parseDouble(store.getConfig(KEY_TEMP_CLASSIFY));
        this.researchMaxSearches = parseInt(store.getConfig(KEY_RESEARCH_MAX_SEARCHES));
        log.info("Agent 参数: 温度 chat={} research={} docqa={} classify={} 研究预算={}（db 优先，env 兜底）",
                temperatureOf("chat"), temperatureOf("research"), temperatureOf("docqa"),
                temperatureOf("classify"), researchMaxSearchesOrDefault());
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
