package top.dddpeter.himate.search;

import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.web.search.WebSearchRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.config.AgentTuningSettings;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.tools.GuardedSearchTool;
import top.dddpeter.himate.search.WebSearchSettings;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLAN-MEDIA-UI R3 后端单测：SearXNG 连接设置运行期生效、Agent 参数（温度/预算）、
 * 动态研究预算守卫。（HQAI 凭证往返在 ModelProfileCatalogTest。）
 */
class PlanMediaUiR3SettingsTest {

    @TempDir
    Path tempDir;

    private HttpServer server;

    private JdbcTemplate newJdbc() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("t.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return jdbc;
    }

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        AtomicInteger hits = new AtomicInteger();
        server.createContext("/search", exchange -> {
            hits.incrementAndGet();
            String body = "{\"results\":[{\"title\":\"t\",\"url\":\"https://a.example/1\",\"content\":\"c\"}]}";
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, b.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(b);
            }
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    // ==================== SearXNG 连接设置 ====================

    @Test
    void searxng连接改完下一轮搜索生效() {
        SessionMetaStore meta = new SessionMetaStore(newJdbc());
        SearxngSettings settings = new SearxngSettings(meta, true,
                "http://localhost:18080", "zh-CN", 8);
        SearXNGSearchEngine engine = new SearXNGSearchEngine(
                settings.baseUrlOrDefault(), settings.languageOrDefault(),
                settings.maxResultsOrDefault(), settings);
        // 初始指向 18080（stub 不在这），搜索失败返回空结果集
        var empty = engine.search(WebSearchRequest.from("q"));
        assertTrue(empty.results().isEmpty(), "默认地址搜不到（stub 不在 18080）");

        // 界面改地址 → 下一轮搜索命中 stub
        settings.saveBaseUrl("http://localhost:" + server.getAddress().getPort());
        var ok = engine.search(WebSearchRequest.from("hello"));
        assertEquals(1, ok.results().size(), "改完地址下一轮搜索即生效");
    }

    @Test
    void searxng启停动态生效_路由层判断() {
        SessionMetaStore meta = new SessionMetaStore(newJdbc());
        SearxngSettings searxng = new SearxngSettings(meta, true,
                "http://localhost:" + server.getAddress().getPort(), "zh-CN", 8);
        WebSearchSettings web = new WebSearchSettings(meta, "searxng", "");
        SearXNGSearchEngine engine = new SearXNGSearchEngine(
                searxng.baseUrlOrDefault(), "zh-CN", 8, searxng);
        var routing = new RoutingSearchEngine(web, searxng, engine, k -> null);

        // 启用：路由到 SearXNG，命中 stub
        assertEquals(1, routing.search(WebSearchRequest.from("q")).results().size());

        // 禁用：动态跳过 SearXNG 且 Tavily 未配置 → 单条结构化配置指引（不空洞 0 条，防 LLM 反复重试）
        searxng.saveEnabled(false);
        var guidance = routing.search(WebSearchRequest.from("q"));
        assertEquals(1, guidance.results().size(), "禁用后返回配置指引而非空结果");
        assertEquals("搜索服务未配置", guidance.results().get(0).title());

        // 重新启用恢复
        searxng.saveEnabled(true);
        assertEquals(1, routing.search(WebSearchRequest.from("q")).results().size());
    }

    @Test
    void searxng参数校验() {
        SessionMetaStore meta = new SessionMetaStore(newJdbc());
        SearxngSettings s = new SearxngSettings(meta, true, "http://x", "zh-CN", 8);
        assertThrows(IllegalArgumentException.class, () -> s.saveMaxResults(0));
        assertThrows(IllegalArgumentException.class, () -> s.saveMaxResults(51));
        s.saveMaxResults(20);
        assertEquals(20, s.maxResultsOrDefault());
        // 尾部斜杠归一
        s.saveBaseUrl("http://x.example/");
        assertEquals("http://x.example", s.baseUrlOrDefault());
    }

    // ==================== Agent 参数 ====================

    @Test
    void agent温度与预算_db优先_env兜底() {
        SessionMetaStore meta = new SessionMetaStore(newJdbc());
        AgentTuningSettings s = new AgentTuningSettings(meta, 0.5, 0.2, 0.2, 0.0, 8, 15, 25, false, true);
        // 未设置 → env 默认
        assertEquals(0.5, s.temperatureOf("chat"));
        assertEquals(0.0, s.temperatureOf("classify"));
        assertEquals(8, s.researchMaxSearchesOrDefault());

        s.saveTemperature("chat", 0.9);
        s.saveTemperature("research", 0.1);
        s.saveResearchMaxSearches(15);
        assertEquals(0.9, s.temperatureOf("chat"));
        assertEquals(0.1, s.temperatureOf("research"));
        assertEquals(0.2, s.temperatureOf("docqa"), "未设置的档仍走 env 默认");
        assertEquals(15, s.researchMaxSearchesOrDefault());
        assertTrue(s.dbTemperatureSet("chat"));
        assertFalse(s.dbTemperatureSet("docqa"));

        // 重建后 db 值保留
        AgentTuningSettings again = new AgentTuningSettings(meta, 0.5, 0.2, 0.2, 0.0, 8, 15, 25, false, true);
        assertEquals(0.9, again.temperatureOf("chat"));
        assertEquals(15, again.researchMaxSearchesOrDefault());

        // 范围校验
        assertThrows(IllegalArgumentException.class, () -> s.saveTemperature("chat", 2.5));
        assertThrows(IllegalArgumentException.class, () -> s.saveTemperature("chat", -0.1));
        assertThrows(IllegalArgumentException.class, () -> s.saveResearchMaxSearches(0));
        assertThrows(IllegalArgumentException.class, () -> s.saveTemperature("nope", 0.5));
    }

    @Test
    void 研究预算守卫动态读取() {
        SessionMetaStore meta = new SessionMetaStore(newJdbc());
        AgentTuningSettings tuning = new AgentTuningSettings(meta, 0.5, 0.2, 0.2, 0.0, 2, 15, 25, false, true);
        dev.langchain4j.web.search.WebSearchEngine stubEngine = req ->
                new dev.langchain4j.web.search.WebSearchResults(
                        dev.langchain4j.web.search.WebSearchInformationResult.from(1L, null, Map.of("q", "x")),
                        List.of(new dev.langchain4j.web.search.WebSearchOrganicResult(
                                "t", java.net.URI.create("https://a.example/1"), null, "c")));
        var delegate = dev.langchain4j.web.search.WebSearchTool.from(stubEngine);
        GuardedSearchTool guard = new GuardedSearchTool(
                delegate, tuning::researchMaxSearchesOrDefault, () -> "s1");

        tuning.saveResearchMaxSearches(1);
        // 第一次放行，第二次超限（预算动态读，保存即生效）
        String r1 = guard.webSearch("a", "s1");
        assertFalse(r1.contains("已达上限"));
        String r2 = guard.webSearch("b", "s1");
        assertTrue(r2.contains("已达上限"), "预算=1 时第二次调用应被拦截");
    }

    @Test
    void 轮数预算与自动续跑_db优先_env兜底且校验范围() {
        SessionMetaStore meta = new SessionMetaStore(newJdbc());
        AgentTuningSettings s = new AgentTuningSettings(meta, 0.5, 0.2, 0.2, 0.0, 8, 15, 25, false, true);

        // env 默认值
        assertEquals(15, s.roundTripsFor("chat"));
        assertEquals(25, s.roundTripsFor("research"));
        assertFalse(s.autoResumeEnabled());
        assertFalse(s.dbRoundTripsSet("chat"));

        // db 保存即生效（assistant 缓存失效由调用方负责，这里只验参数层）
        s.saveRoundTrips("research", 30);
        s.saveRoundTrips("chat", 18);
        s.saveAutoResume(true);
        assertEquals(30, s.roundTripsFor("research"));
        assertEquals(18, s.roundTripsFor("chat"));
        assertTrue(s.autoResumeEnabled());
        assertTrue(s.dbRoundTripsSet("research"));
        assertTrue(s.dbAutoResumeSet());

        // 重读：db 优先
        AgentTuningSettings again = new AgentTuningSettings(meta, 0.5, 0.2, 0.2, 0.0, 8, 15, 25, false, true);
        assertEquals(30, again.roundTripsFor("research"));
        assertEquals(18, again.roundTripsFor("chat"));
        assertTrue(again.autoResumeEnabled());

        // 范围校验（1-999：上限放宽后 999 合法、1000 拒绝）
        assertThrows(IllegalArgumentException.class, () -> s.saveRoundTrips("chat", 0));
        assertThrows(IllegalArgumentException.class, () -> s.saveRoundTrips("chat", 1000));
        assertThrows(IllegalArgumentException.class, () -> s.saveRoundTrips("nope", 10));
    }

    // ==================== WebSearchSettings 兼容 ====================

    @Test
    void webSearchSettings旧构造不破坏() {
        SessionMetaStore meta = new SessionMetaStore(newJdbc());
        WebSearchSettings s = new WebSearchSettings(meta, "searxng", "");
        assertEquals("searxng", s.provider());
        assertFalse(s.tavilyConfigured());
    }
}
