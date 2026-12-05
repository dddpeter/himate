package top.dddpeter.himate.search;

import dev.langchain4j.web.search.WebSearchEngine;
import dev.langchain4j.web.search.WebSearchInformationResult;
import dev.langchain4j.web.search.WebSearchRequest;
import dev.langchain4j.web.search.WebSearchResults;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 搜索引擎路由（PLAN-WEB-TOOLS）：按管理界面当前选择（{@link WebSearchSettings}，
 * SQLite）把搜索委托到 SearXNG 或 Tavily，切换下一次搜索即生效，无需重启。
 *
 * <p>Tavily 引擎惰性构建：API key 经管理界面修改后按 key 变化重建
 * （双重检查锁 + volatile 缓存）。降级规则：选了 tavily 但未配 key 时回退
 * SearXNG；两个引擎都不可用（searxng.enabled=false 且无 key）返回空结果，
 * 不影响应用启动与对话。
 */
public class RoutingSearchEngine implements WebSearchEngine {

    private static final Logger log = LoggerFactory.getLogger(RoutingSearchEngine.class);

    private final WebSearchSettings settings;
    /** SearXNG 引擎；{@code searxng.enabled=false} 时为 null。 */
    private final WebSearchEngine searxng;
    /** Tavily 引擎工厂（由 SearchConfig 提供，隔离对 Tavily 实现类的直接依赖）。 */
    private final Function<String, WebSearchEngine> tavilyFactory;

    private volatile String builtKey;
    private volatile WebSearchEngine tavily;

    public RoutingSearchEngine(WebSearchSettings settings, WebSearchEngine searxng,
            Function<String, WebSearchEngine> tavilyFactory) {
        this.settings = settings;
        this.searxng = searxng;
        this.tavilyFactory = tavilyFactory;
    }

    @Override
    public WebSearchResults search(WebSearchRequest request) {
        if ("tavily".equals(settings.provider())) {
            String key = settings.tavilyApiKey();
            if (!key.isBlank()) {
                return tavilyEngine(key).search(request);
            }
            log.warn("当前搜索引擎为 tavily 但未配置 API key，回退 SearXNG");
        }
        if (searxng != null) {
            return searxng.search(request);
        }
        log.warn("无可用搜索引擎（searxng.enabled=false 且 Tavily 未配置）");
        return new WebSearchResults(
                WebSearchInformationResult.from(0L, null, Map.of("query", request.searchTerms())),
                List.of());
    }

    /** 惰性构建 + key 变更重建（管理界面改 key 后无需重启）。 */
    private WebSearchEngine tavilyEngine(String key) {
        WebSearchEngine current = tavily;
        if (current != null && key.equals(builtKey)) {
            return current;
        }
        synchronized (this) {
            if (tavily == null || !key.equals(builtKey)) {
                log.info("构建 Tavily 搜索引擎（key 已{}）",
                        tavily == null ? "首次配置" : "变更，重建");
                tavily = tavilyFactory.apply(key);
                builtKey = key;
            }
            return tavily;
        }
    }
}
