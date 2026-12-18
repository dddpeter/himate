package top.dddpeter.himate.a2a;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

/**
 * A2A 任务表 CRUD（PLAN-A2A）：a2a_tasks，主键即 A2A taskId，session_id 映射 HiMate 会话（= contextId）。
 *
 * <p>不存完整消息历史——tasks/get 的 history 从 SessionMessageStore 按 sessionId 拉（单一事实源）。
 */
public class A2aTaskStore {

    private final JdbcTemplate jdbc;

    public A2aTaskStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 新建任务行（state=submitted）。 */
    public void create(String id, String sessionId) {
        long now = System.currentTimeMillis();
        jdbc.update("INSERT INTO a2a_tasks (id, session_id, state, created_at, updated_at) VALUES (?, ?, ?, ?, ?)",
                id, sessionId, JsonRpc.States.SUBMITTED, now, now);
    }

    /** 更新状态与最新文本（lastText/error 可空）。 */
    public void update(String id, String state, String lastText, String error) {
        jdbc.update("UPDATE a2a_tasks SET state = ?, last_text = ?, error = ?, updated_at = ? WHERE id = ?",
                state, lastText, error, System.currentTimeMillis(), id);
    }

    /** 按任务 id 查（不存在返回 null）。 */
    public Map<String, Object> find(String id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, session_id, state, created_at, updated_at, last_text, error"
                        + " FROM a2a_tasks WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 某会话的全部任务（时间倒序）。 */
    public List<Map<String, Object>> findBySession(String sessionId) {
        return jdbc.queryForList("SELECT id, session_id, state, created_at, updated_at, last_text, error"
                + " FROM a2a_tasks WHERE session_id = ? ORDER BY created_at DESC", sessionId);
    }

    /** 任务总数（设置页只读面板用）。 */
    public int countAll() {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM a2a_tasks", Integer.class);
        return n == null ? 0 : n;
    }

    /** 级联删除某会话的全部任务行（deleteSession 调用）。 */
    public int deleteBySession(String sessionId) {
        return jdbc.update("DELETE FROM a2a_tasks WHERE session_id = ?", sessionId);
    }
}
