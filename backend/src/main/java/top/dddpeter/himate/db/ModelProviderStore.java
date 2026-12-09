package top.dddpeter.himate.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.model.ModelProfile;
import top.dddpeter.himate.model.ModelProvider;
import top.dddpeter.himate.model.ProviderPresets;

import java.util.List;
import java.util.UUID;

/**
 * 模型提供商目录（llm_providers 表）：凭证收归提供商，模型档案经 provider_id 挂靠。
 *
 * <p>核心职责：
 * <ul>
 *   <li>CRUD（apiKey/keyId/secretKey 为 null = 保留原值，沿用打码回显约定）；</li>
 *   <li>{@link #resolveForProfile(ModelProfile)} 指纹 find-or-create——保存档案未指定
 *       provider_id 时按 (protocol, baseUrl, apiKey, keyId, secretKey) 找现有提供商或自动建；
 *       「从端点导入」批量导入因此天然挂到同一提供商；</li>
 *   <li>{@link #migrateOrphanProfiles(JdbcTemplate)} 存量迁移（幂等）：provider_id 为空的
 *       旧档案按指纹分组归入提供商（同端点同 key = 同一提供商），DbConfig.initSchema
 *       末尾与构造器双入口触发，谁先初始化谁执行。</li>
 * </ul>
 */
@Component
public class ModelProviderStore {

    private static final Logger log = LoggerFactory.getLogger(ModelProviderStore.class);

    private final JdbcTemplate jdbc;

    private static final RowMapper<ModelProvider> ROW_MAPPER = new RowMapper<>() {
        @Override
        public ModelProvider mapRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
            ModelProvider p = new ModelProvider();
            p.setId(rs.getString("id"));
            p.setName(rs.getString("name"));
            p.setProtocol(rs.getString("protocol"));
            p.setBaseUrl(rs.getString("base_url"));
            p.setApiKey(rs.getString("api_key"));
            p.setKeyId(rs.getString("key_id"));
            p.setSecretKey(rs.getString("secret_key"));
            p.setColor(rs.getString("color"));
            return p;
        }
    };

    public ModelProviderStore(JdbcTemplate appJdbcTemplate) {
        // 触发一次建表/迁移（与 DbConfig.initSchema 幂等重复，无害）
        DbConfig.initSchema(appJdbcTemplate);
        this.jdbc = appJdbcTemplate;
    }

    /** 全部提供商（按创建时间正序，模型分组展示顺序与之对齐）。 */
    public List<ModelProvider> list() {
        return jdbc.query("SELECT * FROM llm_providers ORDER BY created_at, id", ROW_MAPPER);
    }

    /** 按 id 查找；不存在返回 null。 */
    public ModelProvider findById(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        var rows = jdbc.query("SELECT * FROM llm_providers WHERE id = ?", ROW_MAPPER, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 挂靠在提供商下的档案数（删除守卫用）。 */
    public long countProfiles(String providerId) {
        Long n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM model_providers WHERE provider_id = ?", Long.class, providerId);
        return n == null ? 0 : n;
    }

    /**
     * 新增或更新提供商（无 id 自动生成）。name/color 为空时按 protocol+baseUrl 推导；
     * apiKey/keyId/secretKey 为 null = 保留原值（打码回显约定：界面空值提交不上来）。
     */
    public ModelProvider upsert(ModelProvider provider) {
        boolean isNew = provider.getId() == null || provider.getId().isBlank();
        if (isNew) {
            if (provider.getName() == null || provider.getName().isBlank()) {
                provider.setName(ProviderPresets.resolveName(provider.getProtocol(), provider.getBaseUrl()));
            }
            if (provider.getColor() == null || provider.getColor().isBlank()) {
                provider.setColor(ProviderPresets.resolveColor(
                        provider.getProtocol(), provider.getBaseUrl(), provider.getName()));
            }
            provider.setId(UUID.randomUUID().toString());
            jdbc.update("""
                    INSERT INTO llm_providers (id, name, protocol, base_url, api_key, key_id, secret_key,
                        color, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    provider.getId(), provider.getName(), provider.getProtocol(), provider.getBaseUrl(),
                    provider.getApiKey(), provider.getKeyId(), provider.getSecretKey(), provider.getColor(),
                    System.currentTimeMillis(), System.currentTimeMillis());
            log.info("已新增模型提供商: {} ({})", provider.getName(), provider.getProtocol());
            return provider;
        }
        ModelProvider old = findById(provider.getId());
        if (old != null) {
            // 协议/端点 null = 保留原值（与凭证同一套打码回显约定）
            if (provider.getProtocol() == null) {
                provider.setProtocol(old.getProtocol());
            }
            if (provider.getBaseUrl() == null) {
                provider.setBaseUrl(old.getBaseUrl());
            }
            if (provider.getApiKey() == null) {
                provider.setApiKey(old.getApiKey());
            }
            if (provider.getKeyId() == null) {
                provider.setKeyId(old.getKeyId());
            }
            if (provider.getSecretKey() == null) {
                provider.setSecretKey(old.getSecretKey());
            }
        }
        // 名称/色留空 = 合并后按完整 protocol+baseUrl 重新推导（用户改名后想回自动名时也走这里）
        if (provider.getName() == null || provider.getName().isBlank()) {
            provider.setName(ProviderPresets.resolveName(provider.getProtocol(), provider.getBaseUrl()));
        }
        if (provider.getColor() == null || provider.getColor().isBlank()) {
            provider.setColor(ProviderPresets.resolveColor(
                    provider.getProtocol(), provider.getBaseUrl(), provider.getName()));
        }
        jdbc.update("""
                UPDATE llm_providers SET name = ?, protocol = ?, base_url = ?, api_key = ?, key_id = ?,
                    secret_key = ?, color = ?, updated_at = ? WHERE id = ?""",
                provider.getName(), provider.getProtocol(), provider.getBaseUrl(), provider.getApiKey(),
                provider.getKeyId(), provider.getSecretKey(), provider.getColor(),
                System.currentTimeMillis(), provider.getId());
        log.info("已更新模型提供商: {} ({})", provider.getName(), provider.getProtocol());
        return provider;
    }

    /** 删除提供商；返回是否确实删除（调用方先做挂靠档案守卫）。 */
    public boolean delete(String id) {
        boolean removed = jdbc.update("DELETE FROM llm_providers WHERE id = ?", id) > 0;
        if (removed) {
            log.info("已删除模型提供商: {}", id);
        }
        return removed;
    }

    /**
     * 指纹 find-or-create：按 (protocol, baseUrl, apiKey, keyId, secretKey) 找现有提供商，
     * 找不到就按注册表推导名/色新建。迁移与运行时档案保存共用，保证同名同提供商。
     */
    public ModelProvider resolveForProfile(ModelProfile profile) {
        return resolveForProfile(jdbc, profile);
    }

    /** 静态核心：迁移路径不构造实例（构造器会重入 initSchema）。 */
    private static ModelProvider resolveForProfile(JdbcTemplate jdbc, ModelProfile profile) {
        String fingerprint = fingerprint(profile.getProtocol(), profile.getBaseUrl(),
                profile.getApiKey(), profile.getKeyId(), profile.getSecretKey());
        for (ModelProvider g : jdbc.query("SELECT * FROM llm_providers ORDER BY created_at, id", ROW_MAPPER)) {
            if (fingerprint.equals(fingerprint(g.getProtocol(), g.getBaseUrl(), g.getApiKey(),
                    g.getKeyId(), g.getSecretKey()))) {
                return g;
            }
        }
        ModelProvider g = new ModelProvider();
        g.setProtocol(profile.getProtocol());
        g.setBaseUrl(profile.getBaseUrl());
        g.setApiKey(profile.getApiKey());
        g.setKeyId(profile.getKeyId());
        g.setSecretKey(profile.getSecretKey());
        if (g.getName() == null || g.getName().isBlank()) {
            g.setName(ProviderPresets.resolveName(g.getProtocol(), g.getBaseUrl()));
        }
        if (g.getColor() == null || g.getColor().isBlank()) {
            g.setColor(ProviderPresets.resolveColor(g.getProtocol(), g.getBaseUrl(), g.getName()));
        }
        g.setId(UUID.randomUUID().toString());
        long now = System.currentTimeMillis();
        jdbc.update("""
                INSERT INTO llm_providers (id, name, protocol, base_url, api_key, key_id, secret_key,
                    color, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                g.getId(), g.getName(), g.getProtocol(), g.getBaseUrl(),
                g.getApiKey(), g.getKeyId(), g.getSecretKey(), g.getColor(), now, now);
        log.info("已新增模型提供商: {} ({})", g.getName(), g.getProtocol());
        return g;
    }

    /**
     * 存量迁移（幂等）：provider_id 为空的档案按指纹分组归入提供商。
     * 以 provider_id IS NULL 为「待迁移」标记，成功回填后不再重跑；
     * 迁移失败不阻断启动（DbConfig 侧 catch），下次启动重试。
     */
    public static void migrateOrphanProfiles(JdbcTemplate jdbc) {
        Long orphan = jdbc.queryForObject(
                "SELECT COUNT(*) FROM model_providers WHERE provider_id IS NULL", Long.class);
        if (orphan == null || orphan == 0) {
            return;
        }
        record Group(String protocol, String baseUrl, String apiKey, String keyId, String secretKey) {
        }
        List<Group> groups = jdbc.query("""
                SELECT DISTINCT protocol, coalesce(base_url, '') AS base_url, coalesce(api_key, '') AS api_key,
                    coalesce(key_id, '') AS key_id, coalesce(secret_key, '') AS secret_key
                FROM model_providers WHERE provider_id IS NULL
                """, (rs, i) -> new Group(rs.getString("protocol"), rs.getString("base_url"),
                rs.getString("api_key"), rs.getString("key_id"), rs.getString("secret_key")));
        for (Group g : groups) {
            ModelProfile probe = new ModelProfile();
            probe.setProtocol(g.protocol());
            probe.setBaseUrl(g.baseUrl().isEmpty() ? null : g.baseUrl());
            probe.setApiKey(g.apiKey().isEmpty() ? null : g.apiKey());
            probe.setKeyId(g.keyId().isEmpty() ? null : g.keyId());
            probe.setSecretKey(g.secretKey().isEmpty() ? null : g.secretKey());
            ModelProvider provider = resolveForProfile(jdbc, probe);
            int updated = jdbc.update("""
                    UPDATE model_providers SET provider_id = ? WHERE provider_id IS NULL
                        AND protocol = ? AND coalesce(base_url, '') = ? AND coalesce(api_key, '') = ?
                        AND coalesce(key_id, '') = ? AND coalesce(secret_key, '') = ?""",
                    provider.getId(), g.protocol(), g.baseUrl(), g.apiKey(), g.keyId(), g.secretKey());
            log.info("提供商迁移: 「{}」 ← {} 个档案", provider.getName(), updated);
        }
    }

    /** 指纹串（null 折叠为空串，分隔符避免拼接歧义）。 */
    private static String fingerprint(String protocol, String baseUrl, String apiKey, String keyId, String secretKey) {
        String proto = protocol == null || protocol.isBlank() ? "" : protocol.trim().toLowerCase();
        return proto + '\u0000' + nz(baseUrl) + '\u0000' + nz(apiKey) + '\u0000' + nz(keyId) + '\u0000' + nz(secretKey);
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }
}
