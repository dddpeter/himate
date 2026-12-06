package top.dddpeter.himate.search;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import dev.langchain4j.web.search.WebSearchEngine;
import dev.langchain4j.web.search.WebSearchInformationResult;
import dev.langchain4j.web.search.WebSearchOrganicResult;
import dev.langchain4j.web.search.WebSearchRequest;
import dev.langchain4j.web.search.WebSearchResults;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * SearXNG 搜索引擎适配器 —— 实现 LangChain4j {@link WebSearchEngine} 接口。
 *
 * <p>SearXNG 是一个开源元搜索引擎，提供 {@code /search?format=json} 的 JSON 搜索接口。
 * LangChain4j 1.x 没有官方 SearXNG 模块，本类把 SearXNG 的响应桥接到标准的
 * {@link WebSearchEngine}，从而可直接配合 {@code WebSearchTool}（工具调用）
 * 或 {@code WebSearchContentRetriever}（RAG）使用。
 *
 * <p>结果治理内建于本类（Hello-Agents 14.4.1 三件套，不依赖模型自律）：
 * URL 去重（host+path 维度）、snippet 截断（控制 Observation token 体积）、
 * 查询结果缓存（TTL，重复问题不重复出网）。
 *
 * <p>响应字段映射：
 * <pre>
 * SearXNG result          → WebSearchOrganicResult
 *   title                 →   title
 *   url                   →   url (URI)
 *   content               →   snippet
 *   (无独立正文，留空)      →   content
 *   engine / publishedDate →  metadata
 * </pre>
 */
public class SearXNGSearchEngine implements WebSearchEngine {

    private static final Logger log = LoggerFactory.getLogger(SearXNGSearchEngine.class);

    private final String baseUrl;
    private final String defaultLanguage;
    private final int defaultMaxResults;
    /**
     * 连接设置（PLAN-MEDIA-UI R3）：非 null 时每次请求读当前值（界面改完下一轮搜索生效）；
     * null 时沿用构造期固定值（旧构造器路径，兼容既有调用方与单测）。
     */
    private final SearxngSettings settings;
    private final HttpClient httpClient;

    /**
     * @param baseUrl            SearXNG 根地址，如 {@code http://localhost:18080}
     * @param defaultLanguage    默认语言，如 {@code zh-CN}（可为空）
     * @param defaultMaxResults  默认返回结果数
     */
    public SearXNGSearchEngine(String baseUrl, String defaultLanguage, int defaultMaxResults) {
        this(baseUrl, defaultLanguage, defaultMaxResults, null);
    }

    /** 运行时可变配置构造（界面连接设置每次请求读取）。 */
    public SearXNGSearchEngine(String baseUrl, String defaultLanguage, int defaultMaxResults,
                               SearxngSettings settings) {
        this.baseUrl = baseUrl == null ? "http://localhost:18080" : baseUrl.replaceAll("/+$", "");
        this.defaultLanguage = defaultLanguage;
        this.defaultMaxResults = defaultMaxResults;
        this.settings = settings;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /** 当前生效根地址（settings 优先，构造值兕底）。 */
    private String effectiveBaseUrl() {
        return settings != null ? settings.baseUrlOrDefault() : baseUrl;
    }

    @Override
    public WebSearchResults search(WebSearchRequest request) {
        String query = request.searchTerms();
        int maxResults = request.maxResults() != null ? request.maxResults()
                : (settings != null ? settings.maxResultsOrDefault() : defaultMaxResults);
        String language = request.language() != null ? request.language()
                : (settings != null ? settings.languageOrDefault() : defaultLanguage);
        Integer startPage = request.startPage();

        // 近期相同查询直接命中缓存，不重复出网（仅首页查询启用缓存）。
        // key 必须含生效地址：界面改 SearXNG 地址后，旧 key 命中会拿到旧实例的结果，
        // 用户会以为「改了地址没生效」
        String cacheKey = effectiveBaseUrl() + "|" + language + "|" + query;
        if (startPage == null || startPage == 1) {
            WebSearchResults cached = cachedResults(cacheKey);
            if (cached != null) {
                log.debug("SearXNG 缓存命中: query=[{}]", query);
                return cached;
            }
        }

        // 构造 SearXNG 查询 URL
        StringBuilder urlBuilder = new StringBuilder(effectiveBaseUrl())
                .append("/search?q=").append(encode(query))
                .append("&format=json")
                .append("&safesearch=").append(Boolean.TRUE.equals(request.safeSearch()) ? 1 : 0);
        if (language != null && !language.isBlank()) {
            urlBuilder.append("&language=").append(encode(language));
        }
        if (startPage != null) {
            urlBuilder.append("&pageno=").append(startPage);
        }
        // 多取一些再截断，提高相关性
        urlBuilder.append("&results_count=").append(Math.min(maxResults * 2, 20));

        String url = urlBuilder.toString();
        log.debug("SearXNG search: query=[{}] language={} maxResults={}", query, language, maxResults);

        try {
            HttpRequest httpRequest = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("Accept", "application/json")
                    .GET()
                    .build();

            HttpResponse<String> response =
                httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                log.warn("SearXNG 返回非 200: {}", response.statusCode());
                return emptyResults(query);
            }

            JSONObject body = JSON.parseObject(response.body());
            JSONArray resultsArray = body.getJSONArray("results");
            if (resultsArray == null || resultsArray.isEmpty()) {
                log.debug("SearXNG 无结果: query=[{}]", query);
                return emptyResults(query);
            }

            List<WebSearchOrganicResult> organic = new ArrayList<>();
            Set<String> seenUrls = new java.util.HashSet<>();
            int count = 0;
            int deduped = 0;
            for (int i = 0; i < resultsArray.size() && count < maxResults; i++) {
                JSONObject item = resultsArray.getJSONObject(i);
                String title = item.getString("title");
                String itemUrl = item.getString("url");
                if (title == null || itemUrl == null) {
                    continue;
                }
                // 跳过 SearXNG 的非网页类结果（如 images/videos/answer，它们的 category 不同）
                String category = item.getString("category");
                if (category != null && !category.equals("general") && !category.equals("web")) {
                    continue;
                }
                // URL 去重（同一 host+path 视为重复，保留首条）
                String dedupKey = dedupKey(itemUrl);
                if (dedupKey != null && !seenUrls.add(dedupKey)) {
                    deduped++;
                    continue;
                }
                String snippet = truncateSnippet(item.getString("content"));
                Map<String, String> metadata = new java.util.HashMap<>();
                if (item.getString("engine") != null) {
                    metadata.put("engine", item.getString("engine"));
                }
                if (item.getString("publishedDate") != null) {
                    metadata.put("publishedDate", item.getString("publishedDate"));
                }

                try {
                    organic.add(WebSearchOrganicResult.from(title, new URI(itemUrl), snippet, null, metadata));
                    count++;
                } catch (Exception e) {
                    log.debug("跳过非法 URL: {}", itemUrl);
                }
            }
            if (deduped > 0) {
                log.debug("SearXNG 去除 {} 条重复结果", deduped);
            }

            WebSearchInformationResult info = WebSearchInformationResult.from(
                    (long) resultsArray.size(), startPage, Map.of("query", query));

            log.debug("SearXNG 返回 {} 条结果（取 {} 条）", resultsArray.size(), organic.size());
            WebSearchResults results = new WebSearchResults(info, organic);
            if (startPage == null || startPage == 1) {
                // 容量治理：超上限先清过期条目，仍超则整体清空（防长期运行内存泄漏）
                if (resultsCache.size() >= CACHE_MAX) {
                    long now = System.currentTimeMillis();
                    resultsCache.entrySet().removeIf(e2 -> now - e2.getValue().at() > CACHE_TTL_MS);
                    if (resultsCache.size() >= CACHE_MAX) {
                        resultsCache.clear();
                    }
                }
                resultsCache.put(cacheKey, new CachedResults(results, System.currentTimeMillis()));
            }
            return results;

        } catch (Exception e) {
            log.error("SearXNG 查询失败: query=[{}]", query, e);
            return emptyResults(query);
        }
    }

    private WebSearchResults emptyResults(String query) {
        return new WebSearchResults(
                WebSearchInformationResult.from(0L, null, Map.of("query", query)),
                List.of());
    }

    // ==================== 结果治理 ====================

    /** 每条 snippet 最大字符数（Observation token 体积控制）。 */
    private static final int MAX_SNIPPET_CHARS = 1200;
    /** 查询缓存 TTL。 */
    private static final long CACHE_TTL_MS = 5 * 60 * 1000L;
    /** 查询缓存最大条数。 */
    private static final int CACHE_MAX = 64;

    private record CachedResults(WebSearchResults results, long at) {}

    private final java.util.concurrent.ConcurrentHashMap<String, CachedResults> resultsCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    private WebSearchResults cachedResults(String key) {
        CachedResults e = resultsCache.get(key);
        if (e == null || System.currentTimeMillis() - e.at() > CACHE_TTL_MS) {
            return null;
        }
        return e.results();
    }

    /** host+path 作为去重键（忽略 query 参数与协议差异）。 */
    private static String dedupKey(String url) {
        try {
            URI u = URI.create(url);
            String host = u.getHost() == null ? "" : u.getHost();
            return host + u.getPath();
        } catch (Exception e) {
            return url;
        }
    }

    private static String truncateSnippet(String snippet) {
        if (snippet == null) {
            return null;
        }
        return snippet.length() <= MAX_SNIPPET_CHARS ? snippet : snippet.substring(0, MAX_SNIPPET_CHARS) + "…";
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
