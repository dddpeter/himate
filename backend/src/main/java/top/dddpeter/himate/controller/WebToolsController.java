package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.search.SearxngSettings;
import top.dddpeter.himate.search.WebSearchSettings;
import top.dddpeter.himate.web.WebFetchProperties;
import top.dddpeter.himate.web.WebFetchSettings;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 联网工具管理端点（PLAN-WEB-TOOLS）：网页抓取总闸/Jina 降级开关、搜索引擎切换、Tavily key。
 *
 * <p>全部照 ShellController 模式：状态与开关存 SQLite（{@link WebFetchSettings} /
 * {@link WebSearchSettings}），改完即时生效，无需重启或重建 assistant。
 * Tavily key 只写不读：GET 端点仅回 {@code tavilyConfigured} 布尔，不回传明文。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class WebToolsController {

    private static final Logger log = LoggerFactory.getLogger(WebToolsController.class);

    private final WebFetchSettings fetchSettings;
    private final WebFetchProperties fetchProperties;
    private final WebSearchSettings searchSettings;
    /** SearXNG 连接设置（PLAN-MEDIA-UI R3）：启用/地址/语言/结果数运行期可改。 */
    private final SearxngSettings searxngSettings;

    public WebToolsController(WebFetchSettings fetchSettings,
                              WebFetchProperties fetchProperties,
                              WebSearchSettings searchSettings,
                              SearxngSettings searxngSettings) {
        this.fetchSettings = fetchSettings;
        this.fetchProperties = fetchProperties;
        this.searchSettings = searchSettings;
        this.searxngSettings = searxngSettings;
    }

    /** 联网工具总览：抓取开关/Jina/预算/截断 + 引擎选择/Tavily 配置状态。 */
    @GetMapping("/tools/web")
    public Map<String, Object> status() {
        Map<String, Object> fetch = new LinkedHashMap<>();
        fetch.put("enabled", fetchSettings.enabled());
        fetch.put("jinaEnabled", fetchSettings.jinaEnabled());
        fetch.put("maxFetches", fetchProperties.getMaxFetches());
        fetch.put("maxContentLength", fetchProperties.getMaxContentLength());
        fetch.put("timeoutSeconds", fetchProperties.getTimeoutSeconds());

        Map<String, Object> search = new LinkedHashMap<>();
        search.put("provider", searchSettings.provider());
        search.put("providers", List.of("searxng", "tavily"));
        search.put("tavilyConfigured", searchSettings.tavilyConfigured());
        search.put("searxngEnabled", searxngSettings.enabledOrDefault());

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("fetch", fetch);
        m.put("search", search);
        return m;
    }

    /** 网页抓取总闸（即时生效；关闭后模型调用会被直接拒绝）。 */
    @PutMapping("/tools/web/fetch/enabled")
    public Map<String, Object> setFetchEnabled(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("enabled");
        if (raw == null) {
            return Map.of("ok", false, "error", "缺少 enabled 参数");
        }
        boolean next = Boolean.parseBoolean(String.valueOf(raw));
        fetchSettings.setEnabled(next);
        log.info("网页抓取总闸经管理界面切换: enabled={}", next);
        return Map.of("ok", true, "enabled", next);
    }

    /** Jina Reader 降级开关：关闭后绝不向 r.jina.ai 发送 URL。 */
    @PutMapping("/tools/web/fetch/jina")
    public Map<String, Object> setJinaEnabled(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("enabled");
        if (raw == null) {
            return Map.of("ok", false, "error", "缺少 enabled 参数");
        }
        boolean next = Boolean.parseBoolean(String.valueOf(raw));
        fetchSettings.setJinaEnabled(next);
        log.info("Jina Reader 降级经管理界面切换: enabled={}", next);
        return Map.of("ok", true, "enabled", next);
    }

    /** 切换搜索引擎（searxng/tavily）；选 tavily 未配 key 时搜索会自动回退 SearXNG。 */
    @PutMapping("/tools/web/search/provider")
    public Map<String, Object> setProvider(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("provider");
        if (raw == null) {
            return Map.of("ok", false, "error", "缺少 provider 参数");
        }
        try {
            String provider = searchSettings.setProvider(String.valueOf(raw));
            return Map.of("ok", true, "provider", provider);
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", e.getMessage());
        }
    }

    /** 保存/清除 Tavily API key（空串 = 清除；保存后下一次搜索即用新 key）。 */
    @PutMapping("/tools/web/search/tavily-key")
    public Map<String, Object> setTavilyKey(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("apiKey");
        if (raw == null) {
            return Map.of("ok", false, "error", "缺少 apiKey 参数");
        }
        searchSettings.setTavilyApiKey(String.valueOf(raw));
        return Map.of("ok", true, "tavilyConfigured", searchSettings.tavilyConfigured());
    }

    // ==================== SearXNG 连接设置（PLAN-MEDIA-UI R3） ====================

    /** SearXNG 连接设置（含各项来源标注）。 */
    @GetMapping("/tools/web/searxng")
    public Map<String, Object> searxngStatus() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", searxngSettings.enabledOrDefault());
        m.put("baseUrl", searxngSettings.baseUrlOrDefault());
        m.put("language", searxngSettings.languageOrDefault());
        m.put("maxResults", searxngSettings.maxResultsOrDefault());
        m.put("enabledSource", searxngSettings.sourceOf(searxngSettings.dbEnabledSet()));
        m.put("baseUrlSource", searxngSettings.sourceOf(searxngSettings.dbBaseUrlSet()));
        m.put("languageSource", searxngSettings.sourceOf(searxngSettings.dbLanguageSet()));
        m.put("maxResultsSource", searxngSettings.sourceOf(searxngSettings.dbMaxResultsSet()));
        return m;
    }

    /** 保存 SearXNG 连接（enabled/baseUrl/language/maxResults 任意子集；下一轮搜索生效）。 */
    @PutMapping("/tools/web/searxng")
    public Map<String, Object> putSearxng(@RequestBody Map<String, Object> body) {
        try {
            if (body.containsKey("enabled")) {
                Object v = body.get("enabled");
                searxngSettings.saveEnabled(Boolean.TRUE.equals(v) || "true".equals(String.valueOf(v)));
            }
            if (body.containsKey("baseUrl")) {
                Object v = body.get("baseUrl");
                searxngSettings.saveBaseUrl(v == null ? "" : String.valueOf(v));
            }
            if (body.containsKey("language")) {
                Object v = body.get("language");
                searxngSettings.saveLanguage(v == null ? "" : String.valueOf(v));
            }
            if (body.containsKey("maxResults")) {
                Object v = body.get("maxResults");
                Integer n = null;
                if (v instanceof Number num) {
                    n = num.intValue();
                } else if (v != null) {
                    n = Integer.parseInt(String.valueOf(v).strip());
                }
                searxngSettings.saveMaxResults(n);
            }
            return searxngStatus();
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", e.getMessage());
        }
    }
}
