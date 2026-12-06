package top.dddpeter.himate.db;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;

/**
 * 登录凭据 SQLite 存取（PLAN-AUTH）。
 *
 * <p>单用户单行模型：{@code auth_credential} 永远只有 id=1 一行，
 * 无记录即「未初始化」。JWT 签名密钥同样落库（app_config 键值），
 * 重启不失效；删除数据目录重建即全端登出。
 */
@Component
public class AuthCredentialStore {

    /** app_config 中存 JWT 签名密钥（Base64，32 字节随机）的键名。 */
    public static final String KEY_JWT_SECRET = "auth.jwt.secret";

    private final JdbcTemplate jdbc;

    public AuthCredentialStore(JdbcTemplate appJdbcTemplate) {
        this.jdbc = appJdbcTemplate;
    }

    /** 是否已设置密码（凭据行存在）。 */
    public boolean isInitialized() {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM auth_credential WHERE id = 1", Integer.class);
        return n != null && n > 0;
    }

    /** 凭据行（password_hash / token_version）；未初始化返回 empty。 */
    public Optional<Map<String, Object>> load() {
        var list = jdbc.queryForList(
                "SELECT password_hash, token_version FROM auth_credential WHERE id = 1");
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    /** 首次设置密码（幂等保护：已存在时拒绝）。 */
    public void insert(String passwordHash) {
        long now = System.currentTimeMillis();
        jdbc.update("INSERT INTO auth_credential (id, password_hash, token_version, created_at, updated_at) "
                + "VALUES (1, ?, 1, ?, ?)", passwordHash, now, now);
    }

    /** 改密码：换哈希并 token_version+1（旧 JWT 全失效）。返回新 token_version。 */
    public int updatePassword(String newPasswordHash) {
        jdbc.update("UPDATE auth_credential SET password_hash = ?, token_version = token_version + 1, "
                + "updated_at = ? WHERE id = 1", newPasswordHash, System.currentTimeMillis());
        return currentTokenVersion();
    }

    /** 当前 token_version（未初始化时为 0，任何 JWT 的 ver 都不会命中）。 */
    public int currentTokenVersion() {
        var list = jdbc.queryForList("SELECT token_version FROM auth_credential WHERE id = 1");
        if (list.isEmpty()) {
            return 0;
        }
        return ((Number) list.get(0).get("token_version")).intValue();
    }

    /** 读 JWT 签名密钥（Base64）；不存在返回 empty。 */
    public Optional<String> loadJwtSecret() {
        var list = jdbc.queryForList(
                "SELECT value FROM app_config WHERE key = ?", KEY_JWT_SECRET);
        return list.isEmpty() ? Optional.empty()
                : Optional.of(String.valueOf(list.get(0).get("value")));
    }

    /** 写 JWT 签名密钥（Base64，仅首次生成时调用）。 */
    public void saveJwtSecret(String base64Secret) {
        jdbc.update("INSERT INTO app_config (key, value, updated_at) VALUES (?, ?, ?) "
                        + "ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at",
                KEY_JWT_SECRET, base64Secret, System.currentTimeMillis());
    }
}
