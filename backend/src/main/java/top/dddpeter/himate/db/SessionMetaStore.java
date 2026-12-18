package top.dddpeter.himate.db;

import org.springframework.dao.DataAccessException;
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

    /** 标题来源：兜底/首条消息。 */
    public static final String TITLE_SOURCE_AUTO = "auto";
    /** 标题来源：LLM 语义标题。 */
    public static final String TITLE_SOURCE_SEMANTIC = "semantic";
    /** 标题来源：用户手动重命名。 */
    public static final String TITLE_SOURCE_USER = "user";

    private final JdbcTemplate jdbc;

    public SessionMetaStore(JdbcTemplate appJdbcTemplate) {
        this.jdbc = appJdbcTemplate;
    }

    // ==================== 历史会话 ====================

    /** 全部会话元数据（按更新时间倒序，含项目归属、归档与置顶标志）。 */
    public List<Map<String, Object>> listSessions() {
        try {
            return jdbc.queryForList(
                    "SELECT s.id, s.title, s.created_at, s.updated_at, s.title_source, s.project_id, "
                            + "s.archived, s.pinned, "
                            + "CASE WHEN EXISTS (SELECT 1 FROM channel_bindings cb WHERE cb.session_id = s.id) "
                            + "THEN 'feishu' "
                            + "WHEN EXISTS (SELECT 1 FROM a2a_tasks t WHERE t.session_id = s.id) THEN 'a2a' "
                            + "ELSE 'web' END AS source "
                            + "FROM sessions s ORDER BY s.updated_at DESC");
        } catch (DataAccessException e) {
            // channel_bindings / a2a_tasks 由各自组件建表，启动早期或精简部署下可能缺席：降级为无来源
            return listSessionsWithoutSource();
        }
    }

    private List<Map<String, Object>> listSessionsWithoutSource() {
        return jdbc.queryForList(
                "SELECT id, title, created_at, updated_at, title_source, project_id, archived, pinned, "
                        + "'web' AS source FROM sessions ORDER BY updated_at DESC");
    }

    /** 新增/更新会话元数据（来源默认 auto）。 */
    public void upsertSession(String sessionId, String title, long createdAt, long updatedAt) {
        upsertSession(sessionId, title, createdAt, updatedAt, TITLE_SOURCE_AUTO);
    }

    /**
     * 新增/更新会话元数据，标题按其来源单向升级。
     *
     * <p>优先级 {@code user > semantic > auto}：
     * <ul>
     *   <li>{@code auto}（兜底/首条消息）只能覆盖仍为 auto 的标题，不会盖掉 LLM 语义标题；</li>
     *   <li>{@code semantic}（LLM 生成）可覆盖 auto 与 semantic，但不覆盖用户重命名；</li>
     *   <li>{@code user}（手动重命名）最高优先级，永远生效。</li>
     * </ul>
     * 这样多窗口下旧快照的 auto 推送不会把已生成的新标题盖掉。
     */
    public void upsertSession(String sessionId, String title, long createdAt, long updatedAt,
                              String titleSource) {
        checkId(sessionId);
        String source = normalizeSource(titleSource);
        jdbc.update("""
                INSERT INTO sessions (id, title, created_at, updated_at, title_source) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    title = CASE
                        WHEN excluded.title_source = 'user' THEN excluded.title
                        WHEN sessions.title_source = 'user' THEN sessions.title
                        WHEN excluded.title_source = 'semantic' THEN excluded.title
                        WHEN sessions.title_source = 'auto' THEN excluded.title
                        ELSE sessions.title END,
                    title_source = CASE
                        WHEN excluded.title_source = 'user' THEN 'user'
                        WHEN sessions.title_source = 'user' THEN 'user'
                        WHEN excluded.title_source = 'semantic' THEN 'semantic'
                        ELSE sessions.title_source END,
                    updated_at = MAX(sessions.updated_at, excluded.updated_at)""",
                sessionId, normalizedTitle(title), createdAt, updatedAt, source);
    }

    /**
     * 新增/更新会话元数据并显式设置项目归属（PUT 带 project_id 时走此路径）。
     *
     * @param projectId 项目 id；null = 置空（移出项目）。与标题同走 upsert，多窗口并发安全。
     */
    public void upsertSessionWithProject(String sessionId, String title, long createdAt, long updatedAt,
                                         String titleSource, String projectId) {
        checkId(sessionId);
        String source = normalizeSource(titleSource);
        jdbc.update("""
                INSERT INTO sessions (id, title, created_at, updated_at, title_source, project_id)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT(id) DO UPDATE SET
                    title = CASE
                        WHEN excluded.title_source = 'user' THEN excluded.title
                        WHEN sessions.title_source = 'user' THEN sessions.title
                        WHEN excluded.title_source = 'semantic' THEN excluded.title
                        WHEN sessions.title_source = 'auto' THEN excluded.title
                        ELSE sessions.title END,
                    title_source = CASE
                        WHEN excluded.title_source = 'user' THEN 'user'
                        WHEN sessions.title_source = 'user' THEN 'user'
                        WHEN excluded.title_source = 'semantic' THEN 'semantic'
                        ELSE sessions.title_source END,
                    updated_at = MAX(sessions.updated_at, excluded.updated_at),
                    project_id = excluded.project_id""",
                sessionId, normalizedTitle(title), createdAt, updatedAt, source, projectId);
    }

    /** 查询会话归属的项目 id；未分组返回 null。 */
    public String projectOfSession(String sessionId) {
        checkId(sessionId);
        var rows = jdbc.queryForList("SELECT project_id FROM sessions WHERE id = ?", sessionId);
        if (rows.isEmpty() || rows.get(0).get("project_id") == null) {
            return null;
        }
        return String.valueOf(rows.get(0).get("project_id"));
    }

    /** 删除项目时解除其下会话的归属（会话保留，回落未分组）。 */
    public void clearProject(String projectId) {
        jdbc.update("UPDATE sessions SET project_id = NULL WHERE project_id = ?", projectId);
    }

    /** 删除会话元数据。 */
    public void deleteSession(String sessionId) {
        checkId(sessionId);
        jdbc.update("DELETE FROM sessions WHERE id = ?", sessionId);
    }

    /**
     * 设置会话归档标志（前端「删除」语义=归档：隐藏不删，可恢复）。
     *
     * <p>归档同时清掉置顶标志：置顶区只收未归档会话，避免「已归档又置顶」的矛盾态。
     *
     * @return false = 该会话服务端无元数据行（前端本地移除即可，无需报错）
     */
    public boolean setArchived(String sessionId, boolean archived) {
        checkId(sessionId);
        return jdbc.update("UPDATE sessions SET archived = ?, pinned = CASE WHEN ? = 1 THEN 0 ELSE pinned END "
                        + "WHERE id = ?",
                archived ? 1 : 0, archived ? 1 : 0, sessionId) > 0;
    }

    /**
     * 设置会话置顶标志（侧栏置顶分区）。
     *
     * <p>已归档会话不参与置顶：置顶时 WHERE 排除 archived = 1 的行，返回 false 即「置顶无效」
     * （调用方无需报错，同步后该会话本就不在置顶区）。
     *
     * @return false = 会话无元数据行，或已归档而无法置顶
     */
    public boolean setPinned(String sessionId, boolean pinned) {
        checkId(sessionId);
        if (pinned) {
            return jdbc.update("UPDATE sessions SET pinned = 1 WHERE id = ? AND archived = 0", sessionId) > 0;
        }
        return jdbc.update("UPDATE sessions SET pinned = 0 WHERE id = ?", sessionId) > 0;
    }

    /** 仅更新标题（LLM 生成后回写，不动 updated_at 排序）；行不存在或已被用户改名返回 false。 */
    public boolean updateTitle(String sessionId, String title) {
        checkId(sessionId);
        return jdbc.update("UPDATE sessions SET title = ?, title_source = 'semantic' "
                        + "WHERE id = ? AND title_source <> 'user'",
                normalizedTitle(title), sessionId) > 0;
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

    /** 只允许 auto / semantic / user，其余（含 null）一律按 auto 处理。 */
    static String normalizeSource(String source) {
        if (TITLE_SOURCE_USER.equals(source) || TITLE_SOURCE_SEMANTIC.equals(source)) {
            return source;
        }
        return TITLE_SOURCE_AUTO;
    }

    private static String normalizedTitle(String title) {
        return title == null || title.isBlank() ? "新会话" : title;
    }
}
