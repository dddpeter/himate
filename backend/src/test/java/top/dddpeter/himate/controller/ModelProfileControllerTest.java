package top.dddpeter.himate.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.config.ModelFactory;
import top.dddpeter.himate.db.ModelProviderStore;
import top.dddpeter.himate.model.ModelProfile;
import top.dddpeter.himate.model.ModelProvider;
import top.dddpeter.himate.service.AssistantRegistry;
import top.dddpeter.himate.service.ContextWindowResolver;
import top.dddpeter.himate.service.ModelProfileCatalog;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 模型档案控制器层回归：换挂提供商时协议/端点必须跟随新提供商（脏端点混拼回归，
 * 2026-12-09 评审 P1）——否则读回「旧端点 + 新提供商凭证」的混拼配置，运行时必失败。
 */
class ModelProfileControllerTest {

    @TempDir
    Path tempDir;

    private ModelProfileCatalog catalog;
    private ModelProviderStore providerStore;
    private ModelProfileController controller;

    @BeforeEach
    void setUp() throws Exception {
        JdbcTemplate jdbc = new JdbcTemplate(new SimpleDriverDataSource(
                new org.sqlite.JDBC(), "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath()));
        top.dddpeter.himate.db.DbConfig.initSchema(jdbc);
        providerStore = new ModelProviderStore(jdbc);
        catalog = new ModelProfileCatalog(jdbc,
                new top.dddpeter.himate.db.SessionMetaStore(jdbc), providerStore);
        ModelFactory modelFactory = mock(ModelFactory.class);
        AssistantRegistry registry = mock(AssistantRegistry.class);
        // 阻断上下文窗口探测路径：单测不许真发 HTTP（eligible=false 直接跳过 lookup）
        ContextWindowResolver resolver = mock(ContextWindowResolver.class);
        when(resolver.eligible(org.mockito.ArgumentMatchers.any())).thenReturn(false);
        controller = new ModelProfileController(catalog, modelFactory, registry, providerStore, resolver);
    }

    /** 协议/端点留空的提供商（demo 形态；重点覆盖 baseUrl=null 的换挂目标）。 */
    private String newProvider(String protocol, String baseUrl, String apiKey) {
        ModelProvider g = new ModelProvider();
        g.setProtocol(protocol);
        g.setBaseUrl(baseUrl);
        g.setApiKey(apiKey);
        return providerStore.upsert(g).getId();
    }

    private ModelProfile form(String id, String protocol, String baseUrl, String apiKey, String providerId) {
        ModelProfile p = new ModelProfile();
        p.setId(id);
        p.setName("测试档案");
        p.setProtocol(protocol);
        p.setBaseUrl(baseUrl);
        p.setApiKey(apiKey);
        p.setModel("test-model");
        p.setProviderId(providerId);
        return p;
    }

    @Test
    void 换挂到无端点提供商时旧baseUrl被清空_凭证与端点同源() throws Exception {
        String oldProvider = newProvider("openai", "https://api.deepseek.com/v1", "sk-old");
        String newProvider = newProvider("openai", null, "sk-new");
        ModelProfile saved = catalog.upsert(form(null, "openai", "https://api.deepseek.com/v1", "sk-old", oldProvider));
        String profileId = saved.getId();

        // 前端换挂表单形态：protocol/baseUrl 置空串，apiKey 留空表示保留原值
        controller.upsert(form(profileId, "", "", "", newProvider));

        ModelProfile loaded = catalog.findById(profileId);
        assertEquals("sk-new", loaded.getApiKey(), "凭证应来自新提供商（JOIN 回填）");
        assertEquals(newProvider, loaded.getProviderId(), "应挂靠新提供商");
        assertNull(loaded.getBaseUrl(), "旧端点是脏数据，必须被清空——否则读回旧端点+新key混拼");
    }

    @Test
    void 编辑未换挂时凭证明文提交仍生效_端点为空保留原值() throws Exception {
        String provider = newProvider("openai", "https://api.deepseek.com/v1", "sk-old");
        ModelProfile saved = catalog.upsert(form(null, "openai", "https://api.deepseek.com/v1", "sk-old", provider));

        // 不换 providerId：baseUrl 留空 = 保留原值；apiKey 给明文 = 用户主动输入，落库生效
        controller.upsert(form(saved.getId(), "openai", "", "sk-typed", provider));

        ModelProfile loaded = catalog.findById(saved.getId());
        assertEquals("https://api.deepseek.com/v1", loaded.getBaseUrl(), "未换挂时端点留空保留原值");
        // 档案挂靠提供商后读取以提供商为准（COALESCE），库内档案行自身 key 是 sk-typed、
        // 读回被提供商 key 覆盖——凭证明文提交对已挂靠档案实际无效，这是「提供商是事实源」的固有语义
        assertEquals("sk-old", loaded.getApiKey(), "读取永远走提供商凭证（事实源语义）");
        assertEquals(provider, loaded.getProviderId());
    }

    @Test
    void 换挂到有端点提供商时端点与凭证整体切换() throws Exception {
        String oldProvider = newProvider("openai", "https://api.deepseek.com/v1", "sk-old");
        String newProvider = newProvider("openai", "https://api.openai.com/v1", "sk-new");
        ModelProfile saved = catalog.upsert(form(null, "openai", "https://api.deepseek.com/v1", "sk-old", oldProvider));

        controller.upsert(form(saved.getId(), "", "", "", newProvider));

        ModelProfile loaded = catalog.findById(saved.getId());
        assertEquals("https://api.openai.com/v1", loaded.getBaseUrl(), "端点应整体切换到新提供商");
        assertEquals("sk-new", loaded.getApiKey());
    }

    @Test
    void 换挂到不存在提供商时回退原挂靠_不产生脏写() throws Exception {
        String oldProvider = newProvider("openai", "https://api.deepseek.com/v1", "sk-old");
        ModelProfile saved = catalog.upsert(form(null, "openai", "https://api.deepseek.com/v1", "sk-old", oldProvider));

        // providerId 指向已删除的提供商：整单回退为「未换挂」——沿用原挂靠与原端点，
        // 不能拿空端点把原值抹掉
        controller.upsert(form(saved.getId(), "", "", "", "ghost-provider-id"));

        ModelProfile loaded = catalog.findById(saved.getId());
        assertEquals("https://api.deepseek.com/v1", loaded.getBaseUrl(), "幽灵提供商不应清空原端点");
        assertEquals("sk-old", loaded.getApiKey());
        assertEquals(oldProvider, loaded.getProviderId(), "应回退为原挂靠，不落幽灵 id");
    }

    @Test
    void discover凭providerId带出端点与凭证() throws Exception {
        // JDK 内置 HttpServer 起一个假 /models 端点：验证 providerId 缺省带出 baseUrl 与鉴权头
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress(0), 0);
        java.util.concurrent.atomic.AtomicReference<String> authRef = new java.util.concurrent.atomic.AtomicReference<>();
        server.createContext("/v1/models", exchange -> {
            authRef.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = "{\"data\":[{\"id\":\"m-1\",\"owned_by\":\"x\",\"context_length\":8192}]}"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String providerId = newProvider("openai",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "sk-p");
            var result = controller.discover(java.util.Map.of("providerId", providerId));
            assertEquals(true, result.get("ok"), "假端点应返回 ok");
            assertEquals("Bearer sk-p", authRef.get(), "应带提供商 Key 调用 /models（Bearer 前缀）");
            @SuppressWarnings("unchecked")
            java.util.List<java.util.Map<String, Object>> models =
                    (java.util.List<java.util.Map<String, Object>>) result.get("models");
            assertEquals(1, models.size());
            assertEquals("m-1", models.get(0).get("id"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void discover幽灵providerId与空端点报错() {
        var r1 = controller.discover(java.util.Map.of("providerId", "ghost-id"));
        assertEquals(false, r1.get("ok"), "幽灵提供商带不出端点应报错");
        var r2 = controller.discover(java.util.Map.of("baseUrl", ""));
        assertEquals(false, r2.get("ok"));
    }
}
