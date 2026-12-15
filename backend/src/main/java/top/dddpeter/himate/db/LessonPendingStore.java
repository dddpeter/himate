package top.dddpeter.himate.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 教训候选落库（{@code lessons_pending} 表，PLAN-LESSON-PIPELINE 阶段 2）。
 *
 * <p>蒸馏产出的候选只是「待确认提案」——模型无直接写权（铁律 2）：落盘到
 * docs/lessons / MEMORY.md 的动作由服务端在用户确认后执行（阶段 3）。
 *
 * <p><b>容错哲学</b>（同 {@code LessonObservationStore}/{@code LlmUsageStatsStore}）：
 * 候选是旁路产物——写失败只 warn 不抛，绝不影响主链路；读失败返回空集合。
 *
 * <p><b>保留策略</b>：阶段 3 的确认卡处置（采纳/丢弃）之外无自动清理——候选是用户
 * 待办事项，悄悄删掉等于丢数据；蒸馏防重靠「本会话已有 PENDING 不再蒸」的触发判定。
 */
@Component
public class LessonPendingStore {

    private static final Logger log = LoggerFactory.getLogger(LessonPendingStore.class);

    /** 候选状态：待确认（蒸馏落库默认值）。 */
    public static final String STATUS_PENDING = "PENDING";
    /** 候选状态：用户已采纳（阶段 3 落盘后流转）。 */
    public static final String STATUS_ADOPTED = "ADOPTED";
    /** 候选状态：用户已丢弃（阶段 3）。 */
    public static final String STATUS_DISCARDED = "DISCARDED";

    /** title 落库钳制长度（与蒸馏解析同口径，存层再钳一次防御）。 */
    static final int MAX_TITLE = 40;
    /** body 落库钳制长度。 */
    static final int MAX_BODY = 300;

    private final JdbcTemplate jdbc;

    public LessonPendingStore(JdbcTemplate appJdbcTemplate) {
        this.jdbc = appJdbcTemplate;
    }

    // ==================== 写入（全部吞异常） ====================

    /** 落一条候选（status 默认 PENDING）。 */
    public void insert(String sessionId, String turnId, String scope, String title, String body,
                       Double confidence, String sourceJson) {
        try {
            jdbc.update("""
                    INSERT INTO lessons_pending (ts, session_id, turn_id, scope, title, body, confidence, source_json)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                    System.currentTimeMillis(), sessionId, turnId, scope,
                    clamp(title, MAX_TITLE), clamp(body, MAX_BODY), confidence, sourceJson);
        } catch (Exception e) {
            log.warn("教训候选落库失败（不影响主链路）: session={} title={} error={}",
                    sessionId, title, e.getMessage());
        }
    }

    // ==================== 状态流转（PLAN-LESSON-CONFIRM-LITE） ====================

    /** 按主键取一条候选（不存在/读失败返回 null）。 */
    public Map<String, Object> findById(Long id) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT * FROM lessons_pending WHERE id = ?", id);
            return rows.isEmpty() ? null : rows.get(0);
        } catch (Exception e) {
            log.warn("教训候选读取失败（返 null）: id={} error={}", id, e.getMessage());
            return null;
        }
    }

    /** 单条候选置为已采纳（同步改 scope：采纳时用户可纠正蒸馏的误判）。非 PENDING 幂等返 false。 */
    public boolean markAdopted(long id, String scope) {
        try {
            return jdbc.update("""
                    UPDATE lessons_pending SET status = 'ADOPTED', scope = ?
                    WHERE id = ? AND status = 'PENDING'""",
                    scope, id) > 0;
        } catch (Exception e) {
            log.warn("教训候选采纳落库失败: id={} error={}", id, e.getMessage());
            return false;
        }
    }

    /** 单条候选置为已丢弃。非 PENDING 幂等返 false。 */
    public boolean markDiscarded(long id) {
        try {
            return jdbc.update("UPDATE lessons_pending SET status = 'DISCARDED' WHERE id = ? AND status = 'PENDING'",
                    id) > 0;
        } catch (Exception e) {
            log.warn("教训候选丢弃落库失败: id={} error={}", id, e.getMessage());
            return false;
        }
    }

    /** 本会话 PENDING 候选（旧→新，确认卡数据源）。读失败返空集合。 */
    public List<Map<String, Object>> listPending(String sessionId) {
        try {
            return jdbc.queryForList(
                    "SELECT * FROM lessons_pending WHERE session_id = ? AND status = 'PENDING' ORDER BY id", sessionId);
        } catch (Exception e) {
            log.warn("教训候选读取失败（返空）: session={} error={}", sessionId, e.getMessage());
            return List.of();
        }
    }

    // ==================== 读取（失败返空） ====================

    /** 本会话候选清单（旧→新）。读失败返空集合。 */
    public List<Map<String, Object>> listBySession(String sessionId) {
        try {
            return jdbc.queryForList("SELECT * FROM lessons_pending WHERE session_id = ? ORDER BY id", sessionId);
        } catch (Exception e) {
            log.warn("教训候选读取失败（返空）: session={} error={}", sessionId, e.getMessage());
            return List.of();
        }
    }

    /**
     * 本会话未处置（PENDING）候选条数——蒸馏防重输入：确认卡没处理完不叠新批。
     * 读失败返 0（宁可多蒸一次，不因读失败永久哑火）。
     */
    public int countPending(String sessionId) {
        try {
            Integer n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM lessons_pending WHERE session_id = ? AND status = 'PENDING'",
                    Integer.class, sessionId);
            return n == null ? 0 : n;
        } catch (Exception e) {
            log.warn("教训候选计数失败（返 0）: session={} error={}", sessionId, e.getMessage());
            return 0;
        }
    }

    private static String clamp(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() > max ? s.substring(0, max) : s;
    }
}
