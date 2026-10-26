package com.example.digitalemployee.search;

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

/**
 * SearXNG 搜索引擎适配器 —— 实现 LangChain4j {@link WebSearchEngine} 接口。
 *
 * <p>SearXNG 是一个开源元搜索引擎，提供 {@code /search?format=json} 的 JSON 搜索接口。
 * LangChain4j 1.x 没有官方 SearXNG 模块，本类把 SearXNG 的响应桥接到标准的
 * {@link WebSearchEngine}，从而可直接配合 {@code WebSearchTool}（工具调用）
 * 或 {@code WebSearchContentRetriever}（RAG）使用。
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
    private final HttpClient httpClient;

    /**
     * @param baseUrl            SearXNG 根地址，如 {@code http://localhost:18080}
     * @param defaultLanguage    默认语言，如 {@code zh-CN}（可为空）
     * @param defaultMaxResults  默认返回结果数
     */
    public SearXNGSearchEngine(String baseUrl, String defaultLanguage, int defaultMaxResults) {
        this.baseUrl = baseUrl == null ? "http://localhost:18080" : baseUrl.replaceAll("/+$", "");
        this.defaultLanguage = defaultLanguage;
        this.defaultMaxResults = defaultMaxResults;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    @Override
    public WebSearchResults search(WebSearchRequest request) {
        String query = request.searchTerms();
        int maxResults = request.maxResults() != null ? request.maxResults() : defaultMaxResults;
        String language = request.language() != null ? request.language() : defaultLanguage;
        Integer startPage = request.startPage();

        // 构造 SearXNG 查询 URL
        StringBuilder urlBuilder = new StringBuilder(baseUrl)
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
        log.info("SearXNG search: query=[{}] language={} maxResults={}", query, language, maxResults);

        try {
            HttpRequest httpRequest = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(20))
                    .header("Accept", "application/json")
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                log.warn("SearXNG 返回非 200: {}", response.statusCode());
                return emptyResults(query);
            }

            JSONObject body = JSON.parseObject(response.body());
            JSONArray resultsArray = body.getJSONArray("results");
            if (resultsArray == null || resultsArray.isEmpty()) {
                log.info("SearXNG 无结果: query=[{}]", query);
                return emptyResults(query);
            }

            List<WebSearchOrganicResult> organic = new ArrayList<>();
            int count = 0;
            for (int i = 0; i < resultsArray.size() && count < maxResults; i++) {
                JSONObject item = resultsArray.getJSONObject(i);
                String title = item.getString("title");
                String itemUrl = item.getString("url");
                if (title == null || itemUrl == null) continue;
                // 跳过 SearXNG 的非网页类结果（如 images/videos/answer，它们的 category 不同）
                String category = item.getString("category");
                if (category != null && !category.equals("general") && !category.equals("web")) {
                    continue;
                }
                String snippet = item.getString("content");
                Map<String, String> metadata = new java.util.HashMap<>();
                if (item.getString("engine") != null) metadata.put("engine", item.getString("engine"));
                if (item.getString("publishedDate") != null) metadata.put("publishedDate", item.getString("publishedDate"));

                try {
                    organic.add(WebSearchOrganicResult.from(title, new URI(itemUrl), snippet, null, metadata));
                    count++;
                } catch (Exception e) {
                    log.debug("跳过非法 URL: {}", itemUrl);
                }
            }

            WebSearchInformationResult info = WebSearchInformationResult.from(
                    (long) resultsArray.size(), startPage, Map.of("query", query));

            log.info("SearXNG 返回 {} 条结果（取 {} 条）", resultsArray.size(), organic.size());
            return new WebSearchResults(info, organic);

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

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
