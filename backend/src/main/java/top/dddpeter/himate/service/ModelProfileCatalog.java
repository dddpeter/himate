package top.dddpeter.himate.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.ModelProviderStore;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.model.ModelProfile;
import top.dddpeter.himate.model.ModelProvider;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

/**
 * 模型档案目录：SQLite 表 model_providers（一模型档案一行），凭证字段读时由
 * LEFT JOIN llm_providers 回填（提供商是事实源；COALESCE 保留旧列作回滚兑底）。
 *
 * <p>替代早期 app_config JSON 数组方案（DbConfig.initSchema 负责旧数据迁移）。
 * default_profile_id 等指针仍走 app_config KV。
 */
@Component
public class ModelProfileCatalog {

    private static final Logger log = LoggerFactory.getLogger(ModelProfileCatalog.class);

    private final JdbcTemplate jdbc;
    private final SessionMetaStore metaStore;
    private final ModelProviderStore providerStore;

    /** 凭证字段以提供商为准（COALESCE 别名保持列名不变，ROW_MAPPER 零改动兼容）。 */
    private static final String SELECT_SQL = """
            SELECT p.id, p.name,
                coalesce(g.protocol, p.protocol) AS protocol,
                coalesce(g.base_url, p.base_url) AS base_url,
                coalesce(g.api_key, p.api_key)   AS api_key,
                coalesce(g.key_id, p.key_id)     AS key_id,
                coalesce(g.secret_key, p.secret_key) AS secret_key,
                p.model, p.max_tokens, p.streaming, p.reasoning, p.context_window, p.vision,
                p.vision_passthrough, p.enabled,
                p.provider_id, g.name AS provider_name, g.color AS provider_color,
                p.created_at, p.updated_at
            FROM model_providers p LEFT JOIN llm_providers g ON p.provider_id = g.id
            """;

    private static final RowMapper<ModelProfile> ROW_MAPPER = new RowMapper<>() {
        @Override
        public ModelProfile mapRow(ResultSet rs, int rowNum) throws SQLException {
            ModelProfile p = new ModelProfile();
            p.setId(rs.getString("id"));
            p.setName(rs.getString("name"));
            p.setProtocol(rs.getString("protocol"));
            p.setBaseUrl(rs.getString("base_url"));
            p.setApiKey(rs.getString("api_key"));
            p.setModel(rs.getString("model"));
            int maxTokens = rs.getInt("max_tokens");
            p.setMaxTokens(rs.wasNull() ? null : maxTokens);
            try {
                p.setStreaming(rs.getBoolean("streaming"));
                p.setReasoning(rs.getBoolean("reasoning"));
                long cw = rs.getLong("context_window");
                p.setContextWindow(rs.wasNull() ? null : cw);
                // HQAI 双凭证（PLAN-MEDIA-UI R3）：旧列缺失时按未配置处理
                p.setKeyId(rs.getString("key_id"));
                p.setSecretKey(rs.getString("secret_key"));
                try {
                    // 三态：NULL=未标注（按支持处理），0=明确不支持，1=支持
                    Object vision = rs.getObject("vision");
                    p.setVision(vision == null ? null : ((Number) vision).intValue() != 0);
                    // 图片直注开关：NOT NULL DEFAULT 0，缺列（启动早期）按关闭处理
                    p.setVisionPassthrough(rs.getInt("vision_passthrough") != 0);
                    p.setEnabled(rs.getInt("enabled") != 0);
                } catch (SQLException ignored) {
                    // 旧表未升级该列时按未标注处理
                }
            } catch (SQLException e) {
                // 旧表未升级列（启动早期），按默认值
            }
            try {
                p.setProviderId(rs.getString("provider_id"));
                p.setProviderName(rs.getString("provider_name"));
                p.setProviderColor(rs.getString("provider_color"));
            } catch (SQLException ignored) {
                // 旧表未升级 provider_id 列（启动早期），按无主处理
            }
            return p;
        }
    };

    public ModelProfileCatalog(JdbcTemplate appJdbcTemplate, SessionMetaStore metaStore,
            ModelProviderStore providerStore) {
        // 触发一次建表/旧数据迁移（与 DbConfig 初始化幂等重复，无害）
        DbConfig.initSchema(appJdbcTemplate);
        this.jdbc = appJdbcTemplate;
        this.metaStore = metaStore;
        this.providerStore = providerStore;
    }

    /** KV 存取（默认档案指针等复用）。 */
    public SessionMetaStore metaStore() {
        return metaStore;
    }

    /** 全部档案（按创建时间正序；凭证/提供商元数据已 JOIN 回填）。 */
    public List<ModelProfile> list() {
        return jdbc.query(SELECT_SQL + " ORDER BY p.created_at, p.id", ROW_MAPPER);
    }

    /** 按 id 查找；不存在返回 null。 */
    public ModelProfile findById(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        var rows = jdbc.query(SELECT_SQL + " WHERE p.id = ?", ROW_MAPPER, id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 新增或更新（无 id 自动生成）。更新时 apiKey/baseUrl/maxTokens/streaming/reasoning/contextWindow 为 null = 保留原值。
     *  provider_id 为空时按凭证指纹 find-or-create 挂靠（「从端点导入」批量导入因此同端点同组）。 */
    public ModelProfile upsert(ModelProfile profile) {
        if (profile.getId() == null || profile.getId().isBlank()) {
            profile.setId(UUID.randomUUID().toString());
        }
        Long existing = jdbc.queryForObject(
                "SELECT COUNT(*) FROM model_providers WHERE id = ?", Long.class, profile.getId());
        long now = System.currentTimeMillis();
        if (existing != null && existing > 0) {
            ModelProfile old = findById(profile.getId());
            // 额度字段的三态约定：null=不修改（沿用旧值），0 或负数=显式清除，正数=写入。
            // 没有 0 这档时，用户把填错的上下文窗口改回"留空"会被静默忽略、清不掉。
            boolean clearMaxTokens = profile.getMaxTokens() != null && profile.getMaxTokens() <= 0;
            boolean clearContextWindow = profile.getContextWindow() != null && profile.getContextWindow() <= 0;
            // 换挂提供商且新提供商无端点（demo/hqai 空端点形态）时，baseUrl=null 不是
            // 「保留原值」而是「跟随提供商（无端点）」——照旧还原会把旧端点混进新提供商凭证
            boolean providerSwitched = old != null && profile.getProviderId() != null
                    && !profile.getProviderId().isBlank()
                    && !profile.getProviderId().equals(old.getProviderId());
            if (old != null) {
                if (profile.getApiKey() == null) {
                    profile.setApiKey(old.getApiKey());
                }
                if (profile.getBaseUrl() == null && !providerSwitched) {
                    profile.setBaseUrl(old.getBaseUrl());
                }
                // HQAI 凭证：null = 不修改（打码回显约定，界面空值提交不上来）
                if (profile.getKeyId() == null) {
                    profile.setKeyId(old.getKeyId());
                }
                if (profile.getSecretKey() == null) {
                    profile.setSecretKey(old.getSecretKey());
                }
                if (profile.getMaxTokens() == null && !clearMaxTokens) {
                    profile.setMaxTokens(old.getMaxTokens());
                }
                if (profile.getStreaming() == null) {
                    profile.setStreaming(old.getStreaming());
                }
                if (profile.getReasoning() == null) {
                    profile.setReasoning(old.getReasoning());
                }
                // 图片直注开关：null = 保留原值（与 streaming/reasoning 同口径）
                if (profile.getVisionPassthrough() == null) {
                    profile.setVisionPassthrough(old.getVisionPassthrough());
                }
                if (profile.getContextWindow() == null && !clearContextWindow) {
                    profile.setContextWindow(old.getContextWindow());
                }
            }
            if (clearMaxTokens) {
                profile.setMaxTokens(null);
            }
            if (clearContextWindow) {
                profile.setContextWindow(null);
            }
            resolveProvider(profile);
            jdbc.update("""
                    UPDATE model_providers SET name = ?, protocol = ?, base_url = ?, api_key = ?,
                        model = ?, max_tokens = ?, streaming = ?, reasoning = ?, context_window = ?,
                        vision = ?, vision_passthrough = ?, enabled = ?, key_id = ?, secret_key = ?,
                        provider_id = ?, updated_at = ? WHERE id = ?""",
                    profile.getName(), profile.getProtocol(), profile.getBaseUrl(), profile.getApiKey(),
                    profile.getModel(), profile.getMaxTokens(),
                    profile.streamingEnabled(), profile.reasoningEnabled(), profile.getContextWindow(),
                    visionToStore(profile), profile.visionPassthroughEnabled() ? 1 : 0,
                    profile.enabledOrDefault() ? 1 : 0,
                    profile.getKeyId(), profile.getSecretKey(), profile.getProviderId(), now, profile.getId());
        } else {
            resolveProvider(profile);
            jdbc.update("""
                    INSERT INTO model_providers (id, name, protocol, base_url, api_key, model, max_tokens,
                        streaming, reasoning, context_window, vision, vision_passthrough, enabled, key_id,
                        secret_key, provider_id, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    profile.getId(), profile.getName(), profile.getProtocol(), profile.getBaseUrl(),
                    profile.getApiKey(), profile.getModel(), profile.getMaxTokens(),
                    profile.streamingEnabled(), profile.reasoningEnabled(), profile.getContextWindow(),
                    visionToStore(profile), profile.visionPassthroughEnabled() ? 1 : 0,
                    profile.enabledOrDefault() ? 1 : 0,
                    profile.getKeyId(), profile.getSecretKey(), profile.getProviderId(), now, now);
        }
        return profile;
    }

    /** provider_id 为空时按凭证指纹 find-or-create 挂靠（必须在 null=保留合并之后调，指纹才完整）。 */
    private void resolveProvider(ModelProfile profile) {
        if (profile.getProviderId() != null && !profile.getProviderId().isBlank()) {
            return;
        }
        ModelProvider g = providerStore.resolveForProfile(profile);
        if (g != null) {
            profile.setProviderId(g.getId());
            profile.setProviderName(g.getName());
            profile.setProviderColor(g.getColor());
        }
    }

    /** 删除档案；返回是否确实删除了。 */
    public boolean delete(String id) {
        boolean removed = jdbc.update("DELETE FROM model_providers WHERE id = ?", id) > 0;
        if (removed) {
            log.info("已删除模型档案: {}", id);
        }
        return removed;
    }

    /**
     * vision 入库值：null=未标注（NULL），true=支持（1），false=明确不支持（0）。
     *
     * <p>不能直接用 {@code visionEnabled()}——它把 null 折叠成 true，
     * 会让「未标注」被固化成「支持」，之后就无法区分用户的显式关闭。
     */
    private static Integer visionToStore(ModelProfile profile) {
        Boolean vision = profile.getVision();
        if (vision == null) {
            return null;
        }
        return vision ? 1 : 0;
    }
}
