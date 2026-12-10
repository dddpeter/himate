package top.dddpeter.himate.search;

import dev.langchain4j.web.search.WebSearchEngine;
import dev.langchain4j.web.search.WebSearchInformationResult;
import dev.langchain4j.web.search.WebSearchRequest;
import dev.langchain4j.web.search.WebSearchResults;
import org.junit.jupiter.api.Test;
import top.dddpeter.himate.db.SessionMetaStore;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RoutingSearchEngine 单测：引擎委托、tavily 无 key 回退、惰性构建与 key 变更重建、
 * 引擎全不可用时返回结构化配置指引。
 */
class RoutingSearchEngineTest {

    /** 记录被调用次数的桩引擎。 */
    private static final class StubEngine implements WebSearchEngine {
        final String name;
        final AtomicInteger calls = new AtomicInteger();

        StubEngine(String name) {
            this.name = name;
        }

        @Override
        public WebSearchResults search(WebSearchRequest request) {
            calls.incrementAndGet();
            return new WebSearchResults(
                    WebSearchInformationResult.from(0L, null, Map.of("engine", name)),
                    List.of());
        }
    }

    private SessionMetaStore memoryStore() {
        return new SessionMetaStore(null) {
            private final java.util.Map<String, String> kv = new java.util.HashMap<>();

            @Override
            public String getConfig(String key) {
                return kv.get(key);
            }

            @Override
            public void putConfig(String key, String value) {
                kv.put(key, value);
            }
        };
    }

    @Test
    void 默认委托searxng() {
        WebSearchSettings settings = new WebSearchSettings(memoryStore(), "searxng", "");
        StubEngine searxng = new StubEngine("searxng");
        AtomicInteger factoryCalls = new AtomicInteger();
        RoutingSearchEngine router = new RoutingSearchEngine(settings, searxng,
                key -> {
                    factoryCalls.incrementAndGet();
                    return new StubEngine("tavily");
                });

        router.search(WebSearchRequest.from("量子计算"));
        router.search(WebSearchRequest.from("量子计算 最新进展"));
        assertEquals(2, searxng.calls.get());
        assertEquals(0, factoryCalls.get());   // 未选 tavily 不构建
    }

    @Test
    void 切换tavily后委托并惰性构建() {
        WebSearchSettings settings = new WebSearchSettings(memoryStore(), "searxng", "");
        settings.setTavilyApiKey("tvly-key-1");
        settings.setProvider("tavily");
        StubEngine searxng = new StubEngine("searxng");
        StubEngine tavily1 = new StubEngine("tavily-1");
        StubEngine tavily2 = new StubEngine("tavily-2");
        AtomicInteger factoryCalls = new AtomicInteger();

        RoutingSearchEngine router = new RoutingSearchEngine(settings, searxng,
                key -> factoryCalls.incrementAndGet() == 1 ? tavily1 : tavily2);

        router.search(WebSearchRequest.from("a"));
        router.search(WebSearchRequest.from("b"));
        assertEquals(1, factoryCalls.get());   // 同 key 只构建一次
        assertEquals(2, tavily1.calls.get());
        assertEquals(0, searxng.calls.get());

        // key 变更 → 重建引擎，下一次搜索即用新实例
        settings.setTavilyApiKey("tvly-key-2");
        router.search(WebSearchRequest.from("c"));
        assertEquals(2, factoryCalls.get());
        assertEquals(1, tavily2.calls.get());
        assertEquals(2, tavily1.calls.get());
    }

    @Test
    void tavily未配key回退searxng() {
        WebSearchSettings settings = new WebSearchSettings(memoryStore(), "tavily", "");
        StubEngine searxng = new StubEngine("searxng");
        RoutingSearchEngine router = new RoutingSearchEngine(settings, searxng,
                key -> new StubEngine("tavily"));

        router.search(WebSearchRequest.from("x"));
        assertEquals(1, searxng.calls.get());
    }

    @Test
    void 引擎全不可用时返回配置指引不抛异常() {
        WebSearchSettings settings = new WebSearchSettings(memoryStore(), "tavily", "");
        RoutingSearchEngine router = new RoutingSearchEngine(settings, null,
                key -> new StubEngine("tavily"));

        WebSearchResults results = router.search(WebSearchRequest.from("任何词"));
        assertEquals(1, results.results().size());
        assertTrue(results.results().get(0).snippet().contains("联网搜索当前不可用"),
                "降级应为结构化配置指引而非空洞 0 条结果");
    }
}
