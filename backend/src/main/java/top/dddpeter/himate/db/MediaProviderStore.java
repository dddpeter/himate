package top.dddpeter.himate.db;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.media.MediaProviderEntity;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 媒体 provider 实例持久层（PLAN-MEDIA-UI R1）：{@code media_providers} 表 CRUD。
 *
 * <p>事实源在 DB；保存后由调用方触发 {@code MediaProviderRegistry.reload()} 生效。
 */
@Component
public class MediaProviderStore {

    private final NamedParameterJdbcTemplate jdbc;

    public MediaProviderStore(org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbc);
    }

    /** 全量实例列表（含禁用，按 priority 升序、同优先级按 id）。 */
    public List<MediaProviderEntity> list() {
        var rows = jdbc.query("""
                SELECT id, type, name, enabled, priority, endpoint, api_key, model,
                       params_json, created_at, updated_at
                FROM media_providers
                ORDER BY priority ASC, id ASC
                """, (rs, i) -> new MediaProviderEntity(
                rs.getString("id"),
                rs.getString("type"),
                rs.getString("name"),
                rs.getInt("enabled") != 0,
                rs.getInt("priority"),
                rs.getString("endpoint"),
                rs.getString("api_key"),
                rs.getString("model"),
                MediaProviderEntity.parseParams(rs.getString("params_json")),
                rs.getLong("created_at"),
                rs.getLong("updated_at")));
        return List.copyOf(rows);
    }

    /** 按实例 id 查找；不存在返回 empty。 */
    public Optional<MediaProviderEntity> find(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        List<MediaProviderEntity> rows = jdbc.query("""
                SELECT id, type, name, enabled, priority, endpoint, api_key, model,
                       params_json, created_at, updated_at
                FROM media_providers WHERE id = :id
                """, Map.of("id", id), (rs, i) -> row(rs));
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** 新增/覆盖保存（幂等 upsert）。id 为业务主键；created_at 首次写入，updated_at 每次刷新。 */
    public void upsert(MediaProviderEntity e) {
        long now = System.currentTimeMillis();
        jdbc.getJdbcTemplate().update("""
                INSERT INTO media_providers (id, type, name, enabled, priority, endpoint, api_key,
                                             model, params_json, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    type = excluded.type, name = excluded.name, enabled = excluded.enabled,
                    priority = excluded.priority, endpoint = excluded.endpoint,
                    api_key = excluded.api_key, model = excluded.model,
                    params_json = excluded.params_json, updated_at = excluded.updated_at
                """,
                e.id(), e.type(), e.name(), e.enabled() ? 1 : 0, e.priority(),
                e.endpoint(), e.apiKey(), e.model(), e.paramsJson(), now, now);
    }

    /** 删除实例；@return 是否确有删除。 */
    public boolean delete(String id) {
        return jdbc.getJdbcTemplate().update("DELETE FROM media_providers WHERE id = ?", id) > 0;
    }

    private MediaProviderEntity row(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new MediaProviderEntity(
                rs.getString("id"),
                rs.getString("type"),
                rs.getString("name"),
                rs.getInt("enabled") != 0,
                rs.getInt("priority"),
                rs.getString("endpoint"),
                rs.getString("api_key"),
                rs.getString("model"),
                MediaProviderEntity.parseParams(rs.getString("params_json")),
                rs.getLong("created_at"),
                rs.getLong("updated_at"));
    }
}
