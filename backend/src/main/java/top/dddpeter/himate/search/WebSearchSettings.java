package top.dddpeter.himate.search;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.SessionMetaStore;

import java.util.Set;

/**
 * 联网搜索运行时设置：引擎选择与 Tavily API key，存 SQLite {@code app_config}
 * （照 {@code tools.ShellSettings} 模式，管理界面改完下一次搜索即生效）。
 *
 * <p>yml/env（{@code agent.web.search.*}、{@code TAVILY_API_KEY}）只作为首次默认值；
 * 一旦管理界面写过就以库里的为准。GET 端点永不回传 key 明文，只回是否已配置。
 */
@Component
public class WebSearchSettings {

    private static final Logger log = LoggerFactory.getLogger(WebSearchSettings.class);

    public static final String KEY_PROVIDER = "tools.web.search.provider";
    public static final String KEY_TAVILY_API_KEY = "tools.web.search.tavily-api-key";

    public static final Set<String> PROVIDERS = Set.of("searxng", "tavily");
    public static final String DEFAULT_PROVIDER = "searxng";

    private final SessionMetaStore store;

    private volatile String provider;
    private volatile String tavilyApiKey;

    public WebSearchSettings(SessionMetaStore store,
            @Value("${agent.web.search.provider:searxng}") String defaultProvider,
            @Value("${agent.web.search.tavily-api-key:}") String envTavilyKey) {
        this.store = store;
        this.provider = normalize(readStored(KEY_PROVIDER, defaultProvider));
        String key = readStored(KEY_TAVILY_API_KEY, envTavilyKey);
        this.tavilyApiKey = key == null ? "" : key.trim();
        log.info("联网搜索设置: provider={} tavilyConfigured={}", provider, tavilyConfigured());
    }

    /** 当前搜索引擎：searxng / tavily。 */
    public String provider() {
        return provider;
    }

    /** 切换引擎并持久化；非法值抛 IllegalArgumentException。 */
    public String setProvider(String next) {
        String normalized = normalize(next);
        if (!PROVIDERS.contains(normalized)) {
            throw new IllegalArgumentException("非法搜索引擎：" + next + "（可选 " + PROVIDERS + "）");
        }
        this.provider = normalized;
        persist(KEY_PROVIDER, normalized);
        log.info("搜索引擎切换为: {}", normalized);
        return normalized;
    }

    /** Tavily API key（仅后端使用，不外露明文）；空串表示未配置。 */
    public String tavilyApiKey() {
        return tavilyApiKey;
    }

    public boolean tavilyConfigured() {
        return tavilyApiKey != null && !tavilyApiKey.isBlank();
    }

    /** 保存/清除 Tavily key（空串或 null = 清除）。 */
    public void setTavilyApiKey(String next) {
        String key = next == null ? "" : next.trim();
        this.tavilyApiKey = key;
        persist(KEY_TAVILY_API_KEY, key);
        log.info("Tavily API key {}", key.isEmpty() ? "已清除" : "已更新");
    }

    private static String normalize(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase();
        return v.isEmpty() ? DEFAULT_PROVIDER : v;
    }

    private void persist(String key, String value) {
        try {
            store.putConfig(key, value);
        } catch (Exception e) {
            log.warn("联网搜索设置保存失败: key={} error={}", key, e.getMessage());
        }
    }

    private String readStored(String key, String fallback) {
        try {
            String v = store.getConfig(key);
            return v == null || v.isBlank() ? fallback : v;
        } catch (Exception e) {
            return fallback;
        }
    }
}
