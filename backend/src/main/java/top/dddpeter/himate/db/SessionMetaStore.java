package top.dddpeter.himate.db;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 会话元数据（历史会话列表）与键值配置的 SQLite 存取。
 *
 * <p>历史会话数据原先只存前端 localStorage，现同步一份到服务端库，跨浏览器可见；
 * 配置表为通用 key-value，当前用于存放最近活跃会话等轻量偏好。
 */
@Component
public class SessionMetaStore {

    /** sessionId 仅允许安全文件名字符（防注入/路径穿越）。 */
    public static final Pattern SAFE_ID = Pattern.compile("^[A-Za-z0-9._-]{1,120}$");
    private static final Pattern SAFE_KEY = Pattern.compile("^[A-Za-z0-9._:-]{1,120}$");

    private final JdbcTemplate jdbc;

    public SessionMetaStore(JdbcTemplate appJdbcTemplate) {
        this.jdbc = appJdbcTemplate;
    }

    // ==================== 历史会话 ====================

    /** 全部会话元数据（按更新时间倒序）。 */
    public List<Map<String, Object>> listSessions() {
        return jdbc.queryForList("SELECT id, title, created_at, updated_at FROM sessions ORDER BY updated_at DESC");
    }

    /** 新增/更新会话元数据。 */
    public void upsertSession(String sessionId, String title, long createdAt, long updatedAt) {
        checkId(sessionId);
        jdbc.update("""
                INSERT INTO sessions (id, title, created_at, updated_at) VALUES (?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    title = excluded.title,
                    updated_at = MAX(sessions.updated_at, excluded.updated_at)""",
                sessionId, title == null || title.isBlank() ? "新会话" : title, createdAt, updatedAt);
    }

    /** 删除会话元数据。 */
    public void deleteSession(String sessionId) {
        checkId(sessionId);
        jdbc.update("DELETE FROM sessions WHERE id = ?", sessionId);
    }

    /** 仅更新标题（LLM 生成后回写，不动 updated_at 排序）；行不存在返回 false。 */
    public boolean updateTitle(String sessionId, String title) {
        checkId(sessionId);
        return jdbc.update("UPDATE sessions SET title = ? WHERE id = ?",
                title == null || title.isBlank() ? "新会话" : title, sessionId) > 0;
    }

    // ==================== 键值配置 ====================

    /** 读取配置值；不存在返回 null。 */
    public String getConfig(String key) {
        checkKey(key);
        var rows = jdbc.queryForList("SELECT value FROM app_config WHERE key = ?", key);
        return rows.isEmpty() ? null : String.valueOf(rows.get(0).get("value"));
    }

    /** 写入配置值（幂等覆盖）。 */
    public void putConfig(String key, String value) {
        checkKey(key);
        jdbc.update("""
                INSERT INTO app_config (key, value, updated_at) VALUES (?, ?, ?)
                ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at""",
                key, value == null ? "" : value, System.currentTimeMillis());
    }

    private static void checkId(String sessionId) {
        if (sessionId == null || !SAFE_ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("非法的 sessionId");
        }
    }

    private static void checkKey(String key) {
        if (key == null || !SAFE_KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("非法的配置键");
        }
    }
}
