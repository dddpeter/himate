package top.dddpeter.himate.a2a;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

/**
 * A2A 任务表 CRUD（PLAN-A2A）：a2a_tasks，主键即 A2A taskId，session_id 映射 HiMate 会话（= contextId）。
 *
 * <p>不存完整消息历史——tasks/get 的 history 从 SessionMessageStore 按 sessionId 拉（单一事实源）。
 *
 * <p>PLAN-A2A-V1 #10：{@code owner_peer} 为归属键（peer 名 / user），跨归属读取一律按「不存在」处理；
 * #17：终态更新带 {@code updated_at} 条件，防看门狗与真实流互相覆盖。
 */
public class A2aTaskStore {

    private final JdbcTemplate jdbc;

    public A2aTaskStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 新建任务行（state=submitted）。 */
    public void create(String id, String sessionId, String owner) {
        long now = System.currentTimeMillis();
        jdbc.update("INSERT INTO a2a_tasks (id, session_id, state, created_at, updated_at, owner_peer)"
                + " VALUES (?, ?, ?, ?, ?, ?)", id, sessionId, JsonRpc.States.SUBMITTED, now, now, owner);
    }

    /** 更新状态与最新文本（lastText/error 可空）。 */
    public void update(String id, String state, String lastText, String error) {
        jdbc.update("UPDATE a2a_tasks SET state = ?, last_text = ?, error = ?, updated_at = ? WHERE id = ?",
                state, lastText, error, System.currentTimeMillis(), id);
    }

    /**
     * 条件终态更新（#17）：仅当行的 updated_at 仍为 expectedUpdatedAt 时写入。
     * 看门狗与真实流并发时「先到者为准」——后到者拿到旧时间戳即放弃。
     */
    public boolean updateIfStale(String id, String state, String lastText, String error, long expectedUpdatedAt) {
        return jdbc.update("UPDATE a2a_tasks SET state = ?, last_text = ?, error = ?, updated_at = ?"
                + " WHERE id = ? AND updated_at = ?", state, lastText, error, System.currentTimeMillis(),
                id, expectedUpdatedAt) > 0;
    }

    /** 按任务 id 查（不存在返回 null）。 */
    public Map<String, Object> find(String id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, session_id, state, created_at, updated_at, last_text, error, owner_peer"
                        + " FROM a2a_tasks WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 归属内读取（#10）：id 存在但 owner 不符返回 null（调用方按 not found 处理，不泄露存在性）。 */
    public Map<String, Object> findOwned(String id, String owner) {
        Map<String, Object> row = find(id);
        return row != null && owner.equals(row.get("owner_peer")) ? row : null;
    }

    /** 某会话的全部任务（时间倒序）。 */
    public List<Map<String, Object>> findBySession(String sessionId) {
        return jdbc.queryForList("SELECT id, session_id, state, created_at, updated_at, last_text, error"
                + " FROM a2a_tasks WHERE session_id = ? ORDER BY created_at DESC", sessionId);
    }

    /** 非终态且 updated_at 早于 before 的任务（#17 看门狗扫描用）。 */
    public List<Map<String, Object>> findStaleNonTerminal(long before) {
        return jdbc.queryForList("SELECT id, updated_at FROM a2a_tasks WHERE state NOT IN (?, ?, ?, ?)"
                + " AND updated_at < ?", JsonRpc.States.COMPLETED, JsonRpc.States.FAILED,
                JsonRpc.States.CANCELED, JsonRpc.States.REJECTED, before);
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
