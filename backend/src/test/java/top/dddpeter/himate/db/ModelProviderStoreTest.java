package top.dddpeter.himate.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.model.ModelProfile;
import top.dddpeter.himate.model.ModelProvider;
import top.dddpeter.himate.model.ProviderPresets;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模型提供商存储单测：CRUD 保留语义、指纹 find-or-create、存量无主档案迁移幂等。
 */
class ModelProviderStoreTest {

    @TempDir
    Path tempDir;

    private JdbcTemplate newJdbc() throws Exception {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        return new JdbcTemplate(ds);
    }

    private ModelProviderStore newStore() throws Exception {
        JdbcTemplate jdbc = newJdbc();
        DbConfig.initSchema(jdbc);
        return new ModelProviderStore(jdbc);
    }

    private ModelProfile probe(String protocol, String baseUrl, String apiKey) {
        ModelProfile p = new ModelProfile();
        p.setProtocol(protocol);
        p.setBaseUrl(baseUrl);
        p.setApiKey(apiKey);
        return p;
    }

    @Test
    void upsert自动命名配色且凭证null保留原值() throws Exception {
        ModelProviderStore store = newStore();
        ModelProvider g = new ModelProvider();
        g.setProtocol("openai");
        g.setBaseUrl("https://api.deepseek.com/v1");
        g.setApiKey("sk-1234567890abcdef");
        ModelProvider saved = store.upsert(g);
        assertNotNull(saved.getId());
        assertEquals("DeepSeek", saved.getName(), "baseUrl host 命中注册表");
        assertEquals("#4D6BFE", saved.getColor());

        // 名称/色空 = 推导；apiKey null = 保留原值（打码回显约定）
        ModelProvider patch = new ModelProvider();
        patch.setId(saved.getId());
        patch.setName("");
        ModelProvider after = store.upsert(patch);
        assertEquals("DeepSeek", after.getName());
        assertEquals("sk-1234567890abcdef", after.getApiKey(), "apiKey null 应保留原值");
    }

    @Test
    void findOrCreate同指纹复用不同指纹新建() throws Exception {
        ModelProviderStore store = newStore();
        ModelProvider a = store.resolveForProfile(
                probe("openai", "https://api.deepseek.com/v1", "sk-aaa"));
        ModelProvider b = store.resolveForProfile(
                probe("openai", "https://api.deepseek.com/v1", "sk-aaa"));
        assertEquals(a.getId(), b.getId(), "同端点同 key = 同一提供商");

        ModelProvider c = store.resolveForProfile(
                probe("openai", "https://api.deepseek.com/v1", "sk-bbb"));
        assertTrue(!c.getId().equals(a.getId()), "同端点不同 key = 不同提供商（不同账号）");
        assertEquals(2, store.list().size());

        // demo 协议无凭证 → 全部归入同一「演示端点」提供商
        ModelProvider d1 = store.resolveForProfile(probe("demo", null, null));
        ModelProvider d2 = store.resolveForProfile(probe("demo", null, null));
        assertEquals(d1.getId(), d2.getId());
        assertEquals("演示端点", d1.getName());
    }

    @Test
    void 删除守卫与无主档案迁移幂等() throws Exception {
        JdbcTemplate jdbc = newJdbc();
        DbConfig.initSchema(jdbc);
        // 模拟存量库：三个无主档案（deepseek×2 同 key + hqai×1）
        jdbc.update("""
                INSERT INTO model_providers (id, name, protocol, base_url, api_key, model, created_at, updated_at)
                VALUES ('p1', 'DeepSeek 官方', 'openai', 'https://api.deepseek.com/v1', 'sk-x', 'deepseek-chat', 1, 1)
                """);
        jdbc.update("""
                INSERT INTO model_providers (id, name, protocol, base_url, api_key, model, created_at, updated_at)
                VALUES ('p2', 'deepseek-reasoner', 'openai', 'https://api.deepseek.com/v1', 'sk-x', 'deepseek-reasoner', 2, 2)
                """);
        jdbc.update("""
                INSERT INTO model_providers (id, name, protocol, model, key_id, secret_key, created_at, updated_at)
                VALUES ('p3', 'HQAI', 'hqai', 'hq-model', 'ak-1', 'sk-1', 3, 3)
                """);

        ModelProviderStore.migrateOrphanProfiles(jdbc);
        // 同指纹的 p1/p2 归同组；p3 独立
        Long groups = jdbc.queryForObject("SELECT COUNT(*) FROM llm_providers", Long.class);
        assertEquals(2, groups, "deepseek 同组 + hqai 独立 = 2 个提供商");
        String g1 = jdbc.queryForObject(
                "SELECT provider_id FROM model_providers WHERE id = 'p1'", String.class);
        String g2 = jdbc.queryForObject(
                "SELECT provider_id FROM model_providers WHERE id = 'p2'", String.class);
        String g3 = jdbc.queryForObject(
                "SELECT provider_id FROM model_providers WHERE id = 'p3'", String.class);
        assertEquals(g1, g2, "同端点同 key 存量档案应归入同一提供商");
        assertTrue(!g1.equals(g3));
        assertEquals("DeepSeek", jdbc.queryForObject(
                "SELECT name FROM llm_providers WHERE id = ?", String.class, g1));

        // 幂等：再跑一次不新增提供商
        ModelProviderStore.migrateOrphanProfiles(jdbc);
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM llm_providers", Long.class));
    }

    @Test
    void countProfiles与delete() throws Exception {
        ModelProviderStore store = newStore();
        ModelProvider g = store.resolveForProfile(probe("openai", "https://api.openai.com/v1", "sk-o"));
        assertEquals(0, store.countProfiles(g.getId()));
        assertTrue(store.delete(g.getId()));
        assertNull(store.findById(g.getId()));
    }

    @Test
    void 预设注册表命中与兜底() {
        assertEquals("DeepSeek", ProviderPresets.resolveName("openai", "https://api.deepseek.com/v1"));
        assertEquals("HQAI 网关", ProviderPresets.resolveName("hqai", null));
        assertEquals("演示端点", ProviderPresets.resolveName("demo", null));
        assertEquals("Mynet", ProviderPresets.resolveName("openai", "https://api.mynet.com/v1"),
                "未命中注册表取二级域名 capitalized");
        assertNotNull(ProviderPresets.resolveColor("openai", "https://unknown.example.com/v1", "某商"));
        assertEquals(ProviderPresets.resolveColor("openai", null, "某商"),
                ProviderPresets.resolveColor("openai", null, "某商"), "同色推导确定性");
    }
}
