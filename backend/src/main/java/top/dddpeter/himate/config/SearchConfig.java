package top.dddpeter.himate.config;

import dev.langchain4j.web.search.WebSearchEngine;
import dev.langchain4j.web.search.WebSearchTool;
import dev.langchain4j.web.search.tavily.TavilyWebSearchEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import top.dddpeter.himate.search.RoutingSearchEngine;
import top.dddpeter.himate.search.SearXNGSearchEngine;
import top.dddpeter.himate.search.WebSearchSettings;

/**
 * 搜索引擎配置（PLAN-WEB-TOOLS）：SearXNG 与 Tavily 双引擎，经
 * {@link RoutingSearchEngine} 按管理界面当前选择（SQLite）运行时切换。
 *
 * <p>条件装配只作用于 SearXNG bean（{@code searxng.enabled}，默认 true）；
 * {@link WebSearchTool} 无条件暴露——即使 SearXNG 关闭，仍可切到 Tavily。
 * 引擎不可达/未配 key 时返回空结果，不影响应用启动（降级语义见 RoutingSearchEngine）。
 */
@Configuration
public class SearchConfig {

    private static final Logger log = LoggerFactory.getLogger(SearchConfig.class);

    @Bean
    @ConditionalOnProperty(name = "searxng.enabled", havingValue = "true", matchIfMissing = true)
    public SearXNGSearchEngine searxngSearchEngine(
            @Value("${searxng.base-url:http://localhost:18080}") String baseUrl,
            @Value("${searxng.language:zh-CN}") String language,
            @Value("${searxng.max-results:8}") int maxResults) {
        log.info("Init SearXNG search engine → {} (lang={}, max={})", baseUrl, language, maxResults);
        return new SearXNGSearchEngine(baseUrl, language, maxResults);
    }

    /**
     * 搜索引擎路由：当前选择与 Tavily key 均来自 {@link WebSearchSettings}（SQLite，
     * 管理界面改完下一次搜索即生效）；Tavily 引擎惰性构建。
     */
    @Bean
    public WebSearchEngine searchEngine(WebSearchSettings settings,
            ObjectProvider<SearXNGSearchEngine> searxng) {
        log.info("Init RoutingSearchEngine (default provider={}, tavilyConfigured={}, searxng={})",
                settings.provider(), settings.tavilyConfigured(), searxng.getIfAvailable() != null);
        return new RoutingSearchEngine(settings, searxng.getIfAvailable(),
                key -> TavilyWebSearchEngine.builder().apiKey(key).build());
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
