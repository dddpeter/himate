package top.dddpeter.himate.search;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.SessionMetaStore;

/**
 * SearXNG 连接设置（PLAN-MEDIA-UI R3）：设置 → 联网的「SearXNG 连接」分组，
 * 存 SQLite {@code app_config}，yml/env（{@code searxng.*}）只作首次默认值。
 *
 * <p>改完下一轮搜索生效：{@link SearXNGSearchEngine} 与 {@link RoutingSearchEngine}
 * 每次请求读取当前值，无需重启或重建引擎。
 */
@Component
public class SearxngSettings {

    private static final Logger log = LoggerFactory.getLogger(SearxngSettings.class);

    public static final String KEY_ENABLED = "searxng.enabled";
    public static final String KEY_BASE_URL = "searxng.base-url";
    public static final String KEY_LANGUAGE = "searxng.language";
    public static final String KEY_MAX_RESULTS = "searxng.max-results";

    private final SessionMetaStore store;
    /** yml/env 首次默认值。 */
    private final boolean envEnabled;
    private final String envBaseUrl;
    private final String envLanguage;
    private final int envMaxResults;

    private volatile Boolean enabled;
    private volatile String baseUrl;
    private volatile String language;
    private volatile Integer maxResults;

    public SearxngSettings(SessionMetaStore store,
                           @Value("${searxng.enabled:true}") boolean envEnabled,
                           @Value("${searxng.base-url:http://localhost:18080}") String envBaseUrl,
                           @Value("${searxng.language:zh-CN}") String envLanguage,
                           @Value("${searxng.max-results:8}") int envMaxResults) {
        this.store = store;
        this.envEnabled = envEnabled;
        this.envBaseUrl = envBaseUrl;
        this.envLanguage = envLanguage;
        this.envMaxResults = envMaxResults;
        this.enabled = parseBool(store.getConfig(KEY_ENABLED));
        this.baseUrl = trimOrNull(store.getConfig(KEY_BASE_URL));
        this.language = trimOrNull(store.getConfig(KEY_LANGUAGE));
        this.maxResults = parseInt(store.getConfig(KEY_MAX_RESULTS));
        log.info("SearXNG 连接设置: enabled={} base={} lang={} max={}（db 优先，env 兜底）",
                enabledOrDefault(), baseUrlOrDefault(), languageOrDefault(), maxResultsOrDefault());
    }

    /** 是否启用（db 值优先；未设置按 env 默认）。 */
    public boolean enabledOrDefault() {
        Boolean v = enabled;
        return v != null ? v : envEnabled;
    }

    /** 服务根地址（db 优先；未设置按 env 默认，再兜底本地默认端口）。 */
    public String baseUrlOrDefault() {
        String v = baseUrl;
        String raw = v != null ? v : (envBaseUrl == null || envBaseUrl.isBlank() ? "http://localhost:18080" : envBaseUrl);
        return raw.replaceAll("/+$", "");
    }

    /** 默认语言（db 优先；未设置按 env 默认）。 */
    public String languageOrDefault() {
        String v = language;
        return v != null ? v : envLanguage;
    }

    /** 默认返回结果数（db 优先；未设置按 env 默认）。 */
    public int maxResultsOrDefault() {
        Integer v = maxResults;
        return v != null ? v : envMaxResults;
    }

    /** 各项来源（"db" / "default"，展示用）。 */
    public String sourceOf(boolean dbSet) {
        return dbSet ? "db" : "default";
    }

    public boolean dbEnabledSet() {
        return enabled != null;
    }

    public boolean dbBaseUrlSet() {
        return baseUrl != null;
    }

    public boolean dbLanguageSet() {
        return language != null;
    }

    public boolean dbMaxResultsSet() {
        return maxResults != null;
    }

    /**
     * 保存启用开关。保存系列方法统一「先落库后改内存」：持久化失败（磁盘满/库锁超时）
     * 抛出时内存保持旧值，本次运行与 DB 不背离（旧顺序先改内存，接口报错但新值已在生效，
     * 重启又回退）。
     */
    public void saveEnabled(boolean value) {
        persist(KEY_ENABLED, String.valueOf(value));
        enabled = value;
    }

    /** 保存服务根地址（空串 = 清除回退默认）。 */
    public void saveBaseUrl(String raw) {
        String v = raw == null ? "" : raw.strip();
        persist(KEY_BASE_URL, v);
        baseUrl = v.isEmpty() ? null : v.replaceAll("/+$", "");
    }

    /** 保存默认语言（空串 = 清除回退默认）。 */
    public void saveLanguage(String raw) {
        String v = raw == null ? "" : raw.strip();
        persist(KEY_LANGUAGE, v);
        language = v.isEmpty() ? null : v;
    }

    /** 保存默认返回结果数（范围 1-50；非法值回退 8）。 */
    public void saveMaxResults(Integer value) {
        if (value == null || value < 1 || value > 50) {
            throw new IllegalArgumentException("结果数须为 1-50 的整数");
        }
        persist(KEY_MAX_RESULTS, String.valueOf(value));
        maxResults = value;
    }

    private void persist(String key, String value) {
        store.putConfig(key, value);
        log.info("SearXNG 设置已保存: {}={}（下一轮搜索生效）", key, value);
    }

    private static String trimOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.strip();
    }

    private static Boolean parseBool(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        if ("true".equalsIgnoreCase(raw.strip())) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(raw.strip())) {
            return Boolean.FALSE;
        }
        return null;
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
