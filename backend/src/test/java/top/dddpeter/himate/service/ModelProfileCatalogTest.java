package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.ModelProviderStore;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.model.ModelProfile;
import top.dddpeter.himate.model.ModelProvider;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 模型提供商表目录单测：建表、upsert 生成/替换 id、查找删除、旧 JSON KV 迁移。
 */
class ModelProfileCatalogTest {

    @TempDir
    Path tempDir;

    private JdbcTemplate newJdbc() throws Exception {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        return new JdbcTemplate(ds);
    }

    private ModelProfileCatalog newCatalog() throws Exception {
        JdbcTemplate jdbc = newJdbc();
        DbConfig.initSchema(jdbc);
        return new ModelProfileCatalog(jdbc, new SessionMetaStore(jdbc), new ModelProviderStore(jdbc));
    }

    private ModelProfile profile(String name) {
        ModelProfile p = new ModelProfile();
        p.setName(name);
        p.setProtocol("openai");
        p.setApiKey("sk-test");
        p.setModel("deepseek-chat");
        return p;
    }

    @Test
    void upsertAssignsIdThenReplacesById() throws Exception {
        ModelProfileCatalog catalog = newCatalog();
        ModelProfile saved = catalog.upsert(profile("DeepSeek"));
        assertNotNull(saved.getId());
        assertEquals(1, catalog.list().size());

        saved.setName("DeepSeek 官方");
        ModelProfile updated = catalog.upsert(saved);
        assertEquals(saved.getId(), updated.getId());
        List<ModelProfile> all = catalog.list();
        assertEquals(1, all.size());
        assertEquals("DeepSeek 官方", all.get(0).getName());
    }

    @Test
    void findByIdAndDelete() throws Exception {
        ModelProfileCatalog catalog = newCatalog();
        ModelProfile saved = catalog.upsert(profile("A"));
        catalog.upsert(profile("B"));

        assertNotNull(catalog.findById(saved.getId()));
        assertNull(catalog.findById("no-such"));
        assertNull(catalog.findById(null));

        assertTrue(catalog.delete(saved.getId()));
        assertFalse(catalog.delete(saved.getId()));
        assertEquals(1, catalog.list().size());
    }

    @Test
    void maxTokensRoundTrip() throws Exception {
        ModelProfileCatalog catalog = newCatalog();
        ModelProfile p = profile("claude");
        p.setProtocol("anthropic");
        p.setMaxTokens(8192);
        catalog.upsert(p);

        ModelProfile loaded = catalog.list().get(0);
        assertEquals(8192, loaded.getMaxTokens());

        // 更新语义：null 字段保留原值（防止前端部分字段更新把其余配置重置）
        loaded.setMaxTokens(null);
        catalog.upsert(loaded);
        assertEquals(8192, catalog.list().get(0).getMaxTokens());
    }

    @Test
    void nullFieldsPreservedOnUpdate() throws Exception {
        ModelProfileCatalog catalog = newCatalog();
        ModelProfile p = profile("mix");
        p.setBaseUrl("https://api.example.com/v1");
        p.setMaxTokens(4096);
        p.setStreaming(false);
        p.setReasoning(true);
        p.setContextWindow(131072L);
        catalog.upsert(p);

        // 只改名称，其余留 null → 全部保留
        ModelProfile rename = new ModelProfile();
        rename.setId(p.getId());
        rename.setName("mix-renamed");
        rename.setProtocol("openai");
        rename.setModel("deepseek-chat");
        catalog.upsert(rename);

        ModelProfile after = catalog.findById(p.getId());
        assertEquals("mix-renamed", after.getName());
        assertEquals("https://api.example.com/v1", after.getBaseUrl());
        assertEquals(4096, after.getMaxTokens());
        assertFalse(after.streamingEnabled());
        assertTrue(after.reasoningEnabled());
        assertEquals(131072L, after.getContextWindow());
        assertEquals("sk-test", after.getApiKey());
    }

    @Test
    void legacyJsonKvMigratedToTable() throws Exception {
        JdbcTemplate jdbc = newJdbc();
        DbConfig.initSchema(jdbc);
        SessionMetaStore metaStore = new SessionMetaStore(jdbc);
        metaStore.putConfig("model_profiles",
                "[{\"id\":\"legacy-1\",\"name\":\"旧档案\",\"protocol\":\"openai\",\"apiKey\":\"sk\",\"model\":\"m\"}]");

        // 再次 initSchema（重启语义）触发 JSON → 表迁移
        DbConfig.initSchema(jdbc);

        var rows = jdbc.queryForList("SELECT * FROM model_providers WHERE id = 'legacy-1'");
        assertEquals(1, rows.size());
        assertEquals("旧档案", rows.get(0).get("name"));
        // KV 已删除
        assertNull(metaStore.getConfig("model_profiles"));
    }

    @Test
    void legacyVisionNotNullMigratedToNullable() throws Exception {
        JdbcTemplate jdbc = newJdbc();
        // 构造上一版遗留表：vision NOT NULL DEFAULT 0
        jdbc.execute("CREATE TABLE model_providers ("
                + "id TEXT PRIMARY KEY, name TEXT NOT NULL, protocol TEXT NOT NULL, base_url TEXT, "
                + "api_key TEXT, model TEXT, max_tokens INTEGER, streaming INTEGER NOT NULL DEFAULT 1, "
                + "reasoning INTEGER NOT NULL DEFAULT 0, vision INTEGER NOT NULL DEFAULT 0, "
                + "enabled INTEGER NOT NULL DEFAULT 1, context_window INTEGER, "
                + "created_at INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0)");
        jdbc.update("INSERT INTO model_providers (id, name, protocol, vision) VALUES ('p1', '旧档案', 'openai', 0)");

        // 重启语义：initSchema 触发事务内重建表
        DbConfig.initSchema(jdbc);

        var rows = jdbc.queryForList("SELECT vision FROM model_providers WHERE id = 'p1'");
        assertEquals(1, rows.size());
        assertNull(rows.get(0).get("vision"), "历史 0 应迁移为 NULL（未标注）");
        boolean visionNullable = jdbc.queryForList("PRAGMA table_info(model_providers)").stream()
                .filter(c -> "vision".equals(String.valueOf(c.get("name"))))
                .anyMatch(c -> c.get("notnull") != null && ((Number) c.get("notnull")).intValue() == 0);
        assertTrue(visionNullable, "vision 列应已改为可空");
        var legacy = jdbc.queryForList(
                "SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'model_providers_legacy'");
        assertTrue(legacy.isEmpty(), "重建后不应残留 legacy 半套状态");
    }

    @Test
    void 额度字段三态_null继承_正数写入_零清除() throws Exception {
        ModelProfileCatalog catalog = newCatalog();
        ModelProfile created = profile("glm");
        created.setContextWindow(200000L);
        created.setMaxTokens(96000);
        ModelProfile saved = catalog.upsert(created);

        // null = 不修改，沿用旧值
        ModelProfile patch = profile("glm");
        patch.setId(saved.getId());
        patch.setApiKey(null);
        ModelProfile afterNull = catalog.upsert(patch);
        assertEquals(200000L, afterNull.getContextWindow(), "null 应保留原值");
        assertEquals(96000, afterNull.getMaxTokens(), "null 应保留原值");

        // 0 = 显式清除（用户把填错的额度改回留空）
        ModelProfile clear = profile("glm");
        clear.setId(saved.getId());
        clear.setApiKey(null);
        clear.setContextWindow(0L);
        clear.setMaxTokens(0);
        ModelProfile afterClear = catalog.upsert(clear);
        assertNull(afterClear.getContextWindow(), "0 应清除为 null");
        assertNull(afterClear.getMaxTokens(), "0 应清除为 null");

        // 正数 = 写入新值（覆盖清除后的 null）
        ModelProfile reset = profile("glm");
        reset.setId(saved.getId());
        reset.setApiKey(null);
        reset.setContextWindow(128000L);
        reset.setMaxTokens(8192);
        ModelProfile afterReset = catalog.upsert(reset);
        assertEquals(128000L, afterReset.getContextWindow());
        assertEquals(8192, afterReset.getMaxTokens());
    }

    @Test
    void enabled默认启用且可显式关闭() throws Exception {
        ModelProfileCatalog catalog = newCatalog();
        ModelProfile saved = catalog.upsert(profile("glm"));
        assertTrue(saved.enabledOrDefault(), "未标注 = 启用");

        ModelProfile off = profile("glm");
        off.setId(saved.getId());
        off.setApiKey(null);
        off.setEnabled(false);
        ModelProfile afterOff = catalog.upsert(off);
        assertFalse(afterOff.enabledOrDefault(), "显式关闭后不再启用");

        ModelProfile on = profile("glm");
        on.setId(saved.getId());
        on.setApiKey(null);
        ModelProfile afterOn = catalog.upsert(on);
        assertTrue(afterOn.enabledOrDefault(), "编辑其他字段不会重置开关（enabled 为 null 时按启用）");
    }

    @Test
    void vision未标注按支持处理() throws Exception {
        ModelProfileCatalog catalog = newCatalog();
        ModelProfile saved = catalog.upsert(profile("glm"));
        assertTrue(saved.visionEnabled(), "未标注 = 支持读图（绝大多数模型都支持）");

        ModelProfile off = profile("glm");
        off.setId(saved.getId());
        off.setApiKey(null);
        off.setVision(false);
        assertFalse(catalog.upsert(off).visionEnabled(), "显式关闭后不按支持处理");
    }

    @Test
    void visionPassthrough默认关闭且可按档案开启() throws Exception {
        ModelProfileCatalog catalog = newCatalog();
        ModelProfile saved = catalog.upsert(profile("glm"));
        assertFalse(saved.visionPassthroughEnabled(), "未标注 = 关闭（默认走路径标签路线）");

        ModelProfile on = profile("glm");
        on.setId(saved.getId());
        on.setApiKey(null);
        on.setVisionPassthrough(true);
        assertTrue(catalog.upsert(on).visionPassthroughEnabled(), "显式开启后 ImageContent 直注");

        // null = 保留原值：编辑其他字段不重置开关（读回落库值验证）
        ModelProfile edit = profile("glm");
        edit.setId(saved.getId());
        edit.setApiKey(null);
        ModelProfile afterEdit = catalog.upsert(edit);
        assertTrue(afterEdit.visionPassthroughEnabled(), "visionPassthrough 为 null 时保留原值");

        ModelProfile off = profile("glm");
        off.setId(saved.getId());
        off.setApiKey(null);
        off.setVisionPassthrough(false);
        assertFalse(catalog.upsert(off).visionPassthroughEnabled(), "可显式关闭");
    }

    @Test
    void 档案保存自动挂靠提供商且读时回填凭证() throws Exception {
        ModelProfileCatalog catalog = newCatalog();
        ModelProfile saved = profile("DeepSeek 官方");
        saved.setBaseUrl("https://api.deepseek.com/v1");
        catalog.upsert(saved);
        assertNotNull(saved.getProviderId(), "无主档案保存时应 find-or-create 挂靠提供商");

        // 同凭证第二档案 → 同一提供商（「从端点导入」批量导入同组的关键语义）
        ModelProfile second = profile("deepseek-reasoner");
        second.setBaseUrl("https://api.deepseek.com/v1");
        catalog.upsert(second);
        assertEquals(saved.getProviderId(), second.getProviderId());
        assertEquals(1, countProviders());

        // 读时凭证以提供商为准（JOIN 回填），档案名/模型名各自独立
        ModelProfile loaded = catalog.findById(saved.getId());
        assertEquals("sk-test", loaded.getApiKey());
        assertEquals("DeepSeek", loaded.getProviderName(), "按 baseUrl 注册表推导");
        assertNotNull(loaded.getProviderColor());

        // 提供商改 key → 两个档案读时都拿到新 key（提供商是事实源）
        ModelProviderStore store = new ModelProviderStore(newJdbc());
        ModelProvider g = store.findById(saved.getProviderId());
        g.setApiKey("sk-new");
        store.upsert(g);
        assertEquals("sk-new", catalog.findById(saved.getId()).getApiKey());
        assertEquals("sk-new", catalog.findById(second.getId()).getApiKey());
    }

    private long countProviders() throws Exception {
        JdbcTemplate jdbc = newJdbc();
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM llm_providers", Long.class);
        return n == null ? 0 : n;
    }
}
