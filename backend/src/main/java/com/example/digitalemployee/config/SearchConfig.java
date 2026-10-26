package com.example.digitalemployee.config;

import com.example.digitalemployee.search.SearXNGSearchEngine;
import dev.langchain4j.web.search.WebSearchEngine;
import dev.langchain4j.web.search.WebSearchTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 搜索引擎配置：注册 SearXNG 作为 {@link WebSearchEngine}，
 * 并暴露 {@link WebSearchTool} 供 RESEARCH 意图的 AiService 使用。
 *
 * <p>仅在 {@code searxng.enabled=true}（默认 true）时生效。
 * 当 SearXNG 不可达时，{@link SearXNGSearchEngine} 返回空结果，不影响应用启动。
 */
@Configuration
@ConditionalOnProperty(name = "searxng.enabled", havingValue = "true", matchIfMissing = true)
public class SearchConfig {

    private static final Logger log = LoggerFactory.getLogger(SearchConfig.class);

    @Bean
    public WebSearchEngine searxngSearchEngine(
            @Value("${searxng.base-url:http://localhost:18080}") String baseUrl,
            @Value("${searxng.language:zh-CN}") String language,
            @Value("${searxng.max-results:8}") int maxResults) {
        log.info("Init SearXNG search engine → {} (lang={}, max={})", baseUrl, language, maxResults);
        return new SearXNGSearchEngine(baseUrl, language, maxResults);
    }

    /**
     * 把搜索引擎包装成 LLM 可调用的工具（{@code searchWeb(query)}）。
     * RESEARCH 意图的 AiService 会注册此工具，LLM 可自主多轮搜索。
     */
    @Bean
    public WebSearchTool webSearchTool(WebSearchEngine searchEngine) {
        log.info("Init WebSearchTool backed by {}", searchEngine.getClass().getSimpleName());
        return WebSearchTool.from(searchEngine);
    }
}
