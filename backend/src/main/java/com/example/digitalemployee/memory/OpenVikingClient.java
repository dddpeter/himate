package com.example.digitalemployee.memory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * OpenViking 共享记忆客户端（HTTP）。
 *
 * <p>仅封装两条已实测契约：
 * <ul>
 *   <li>语义检索 {@code POST /api/v1/search/search} → {@code result.memories[]}</li>
 *   <li>记忆写入 {@code POST /api/v1/sessions/{sid}/messages}（auto-commit 自动提取长期记忆）</li>
 * </ul>
 *
 * <p>错误策略：任何失败都不抛出——search 返回空列表、save 返回 false，由调用方降级。
 */
@Component
public class OpenVikingClient {

    private static final Logger log = LoggerFactory.getLogger(OpenVikingClient.class);

    private final RestClient restClient;
    private final String sessionId;
    private final int searchLimit;

    /** 单条共享记忆命中。 */
    public record MemoryHit(String uri, double score, String abstractText) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class SearchResponse {
        public SearchResult result;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class SearchResult {
        public List<MemoryItem> memories;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class MemoryItem {
        public String uri;
        public double score;
        public String abstractText;

        @com.fasterxml.jackson.annotation.JsonProperty("abstract")
        public void setAbstractText(String v) { this.abstractText = v; }
    }

    public OpenVikingClient(@Value("${openviking.base-url:http://10.16.11.90:1933}") String baseUrl,
                            @Value("${openviking.api-key:}") String apiKey,
                            @Value("${openviking.session-prefix:digital-employee}") String sessionPrefix,
                            @Value("${openviking.search-limit:5}") int searchLimit) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) Duration.ofSeconds(5).toMillis());
        factory.setReadTimeout((int) Duration.ofSeconds(10).toMillis());
        RestClient.Builder builder = RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory);
        if (apiKey != null && !apiKey.isBlank()) {
            builder.defaultHeader("X-API-Key", apiKey);
        }
        this.restClient = builder.build();
        this.sessionId = sessionPrefix + "-" + LocalDate.now();
        this.searchLimit = searchLimit;
        log.info("OpenVikingClient 初始化: base-url={}, auth={}, session={}, searchLimit={}",
                baseUrl, apiKey != null && !apiKey.isBlank() ? "api-key" : "none", sessionId, searchLimit);
    }

    /** 语义检索共享记忆；失败返回空列表（不抛异常）。 */
    public List<MemoryHit> search(String query) {
        try {
            SearchResponse resp = restClient.post()
                    .uri("/api/v1/search/search")
                    .body(Map.of("query", query, "limit", searchLimit))
                    .retrieve()
                    .body(SearchResponse.class);
            if (resp == null || resp.result == null || resp.result.memories == null) {
                return List.of();
            }
            return resp.result.memories.stream()
                    .map(m -> new MemoryHit(m.uri, m.score, m.abstractText))
                    .toList();
        } catch (Exception e) {
            log.warn("OpenViking 检索失败（已降级为空结果）: {}", e.getMessage());
            return List.of();
        }
    }

    /** 写入一条共享记忆（auto-commit 自动提取）；失败返回 false（不抛异常）。 */
    public boolean save(String role, String content) {
        try {
            restClient.post()
                    .uri("/api/v1/sessions/{sid}/messages", sessionId)
                    .body(Map.of("role", role, "content", content))
                    .retrieve()
                    .body(String.class);
            return true;
        } catch (Exception e) {
            log.warn("OpenViking 写入失败: {}", e.getMessage());
            return false;
        }
    }
}
