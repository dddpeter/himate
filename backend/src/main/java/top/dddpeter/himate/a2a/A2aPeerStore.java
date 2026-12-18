package top.dddpeter.himate.a2a;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

/**
 * A2A 对端存储（PLAN-A2A-V1 #9/#15）：{@code a2a_peers}（入站凭证，只存 SHA-256 hash）与
 * {@code a2a_outbound_peers}（出站对端配置）两张表的 CRUD。
 *
 * <p>明文 token 只在生成时返回一次（{@link #createPeer}），库中永不落明文——与
 * {@code AuthCredentialStore} 的密码 hash 存储同口径。
 */
public class A2aPeerStore {

    private final JdbcTemplate jdbc;

    public A2aPeerStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ==================== 入站 peer 凭证 ====================

    /** 新建 peer：token 明文由调用方生成并只返回一次，这里只落 hash。已存在抛 IllegalStateException。 */
    public void createPeer(String name, String tokenHash, int rateLimitPerMin) {
        if (findPeer(name) != null) {
            throw new IllegalStateException("peer already exists: " + name);
        }
        jdbc.update("INSERT INTO a2a_peers (name, token_hash, enabled, rate_limit_per_min, created_at)"
                + " VALUES (?, ?, 1, ?, ?)", name, tokenHash, rateLimitPerMin, System.currentTimeMillis());
    }

    /** 按 token hash 查启用的 peer；不存在/已禁用返回 null。 */
    public Map<String, Object> findEnabledByHash(String tokenHash) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT name, token_hash, enabled, rate_limit_per_min, created_at, last_used_at"
                        + " FROM a2a_peers WHERE token_hash = ? AND enabled = 1", tokenHash);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> findPeer(String name) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT name, token_hash, enabled, rate_limit_per_min, created_at, last_used_at"
                        + " FROM a2a_peers WHERE name = ?", name);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 全部 peer 元数据（不含 token_hash）。 */
    public List<Map<String, Object>> listPeers() {
        return jdbc.queryForList("SELECT name, enabled, rate_limit_per_min, created_at, last_used_at"
                + " FROM a2a_peers ORDER BY created_at");
    }

    public void touch(String name) {
        jdbc.update("UPDATE a2a_peers SET last_used_at = ? WHERE name = ?", System.currentTimeMillis(), name);
    }

    public void setEnabled(String name, boolean enabled) {
        jdbc.update("UPDATE a2a_peers SET enabled = ? WHERE name = ?", enabled ? 1 : 0, name);
    }

    /** 吊销 = 删行（hash 一并清除，token 立即失效）。 */
    public int deletePeer(String name) {
        return jdbc.update("DELETE FROM a2a_peers WHERE name = ?", name);
    }

    // ==================== 出站对端 ====================

    /** 新建/覆盖出站对端（token 为对端要求的 Bearer，明文存储——它是对端的凭证不是本机的）。 */
    public void upsertOutbound(String name, String url, String token, String tenant, String capabilities) {
        if (findOutbound(name) != null) {
            jdbc.update("UPDATE a2a_outbound_peers SET url = ?, token = ?, tenant = ?, capabilities = ?"
                    + " WHERE name = ?", url, token, tenant, capabilities, name);
            return;
        }
        jdbc.update("INSERT INTO a2a_outbound_peers (name, url, token, tenant, enabled, capabilities, created_at)"
                + " VALUES (?, ?, ?, ?, 1, ?, ?)", name, url, token, tenant, capabilities, System.currentTimeMillis());
    }

    public Map<String, Object> findOutbound(String name) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT name, url, token, tenant, enabled, capabilities, created_at"
                        + " FROM a2a_outbound_peers WHERE name = ?", name);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public List<Map<String, Object>> listOutbound() {
        return jdbc.queryForList("SELECT name, url, token, tenant, enabled, capabilities, created_at"
                + " FROM a2a_outbound_peers ORDER BY created_at");
    }

    public List<Map<String, Object>> listEnabledOutbound() {
        return jdbc.queryForList("SELECT name, url, token, tenant, enabled, capabilities, created_at"
                + " FROM a2a_outbound_peers WHERE enabled = 1 ORDER BY created_at");
    }

    public void setOutboundEnabled(String name, boolean enabled) {
        jdbc.update("UPDATE a2a_outbound_peers SET enabled = ? WHERE name = ?", enabled ? 1 : 0, name);
    }

    public int deleteOutbound(String name) {
        return jdbc.update("DELETE FROM a2a_outbound_peers WHERE name = ?", name);
    }
}
