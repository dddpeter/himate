package top.dddpeter.himate.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 定时任务持久化（PLAN-CAPABILITY-UPGRADES 一，表结构见 DbConfig cron_jobs）。
 * 纯 CRUD；触发调度与执行在 {@code cron.CronManager}/{@code cron.CronDelivery}。
 */
@Component
public class CronJobStore {

    private static final Logger log = LoggerFactory.getLogger(CronJobStore.class);

    /** 一条定时任务。 */
    public record CronJob(
            String id,
            String name,
            String scheduleSpec,
            String sessionId,
            String prompt,
            String taskType, // TEXT | AGENT
            String modelId,
            boolean enabled,
            long lastRunAt,
            String lastStatus, // ok / error / missed / ''
            String lastError,
            long createdAt) {
    }

    private final JdbcTemplate jdbc;
    private final AtomicInteger seq = new AtomicInteger();

    public CronJobStore(JdbcTemplate appJdbcTemplate) {
        this.jdbc = appJdbcTemplate;
    }

    private static CronJob mapRow(Map<String, Object> r) {
        return new CronJob(
                String.valueOf(r.get("id")),
                String.valueOf(r.get("name")),
                String.valueOf(r.get("schedule_spec")),
                String.valueOf(r.get("session_id")),
                String.valueOf(r.get("prompt")),
                String.valueOf(r.get("task_type")),
                r.get("model_id") == null ? null : String.valueOf(r.get("model_id")),
                ((Number) r.get("enabled")).intValue() != 0,
                ((Number) r.get("last_run_at")).longValue(),
                String.valueOf(r.get("last_status")),
                String.valueOf(r.get("last_error")),
                ((Number) r.get("created_at")).longValue());
    }

    private static final String COLUMNS = """
            id, name, schedule_spec, session_id, prompt, task_type, model_id,
            enabled, last_run_at, last_status, last_error, created_at""";

    /** 新建任务（字段由调用方先行校验：name≤80/prompt≤2000/spec 可解析）。 */
    public CronJob create(String name, String scheduleSpec, String sessionId, String prompt,
                          String taskType, String modelId) {
        String id = "cj-" + System.currentTimeMillis() + "-" + seq.incrementAndGet();
        long now = System.currentTimeMillis();
        jdbc.update("""
                        INSERT INTO cron_jobs (id, name, schedule_spec, session_id, prompt, task_type, model_id,
                            enabled, last_run_at, last_status, last_error, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, 1, 0, '', '', ?)""",
                id, name, scheduleSpec, sessionId, prompt, taskType, modelId, now);
        return findById(id);
    }

    /** 更新任务的可编辑字段（spec/prompt/type/model）；不存在返回 null。 */
    public CronJob update(String id, String name, String scheduleSpec, String prompt,
                          String taskType, String modelId) {
        int n = jdbc.update("""
                        UPDATE cron_jobs SET name=?, schedule_spec=?, prompt=?, task_type=?, model_id=? WHERE id=?""",
                name, scheduleSpec, prompt, taskType, modelId, id);
        return n > 0 ? findById(id) : null;
    }

    /** 启/停任务。 */
    public boolean setEnabled(String id, boolean enabled) {
        return jdbc.update("UPDATE cron_jobs SET enabled=? WHERE id=?", enabled ? 1 : 0, id) > 0;
    }

    /** 记录一次执行结果（触发时间与状态一并落库）。 */
    public void recordRun(String id, long runAt, String status, String error) {
        jdbc.update("UPDATE cron_jobs SET last_run_at=?, last_status=?, last_error=? WHERE id=?",
                runAt, status, error == null ? "" : error, id);
    }

    /** 按 id 查；不存在返回 null。 */
    public CronJob findById(String id) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT " + COLUMNS + " FROM cron_jobs WHERE id=?", id);
        return rows.isEmpty() ? null : mapRow(rows.get(0));
    }

    /** 某会话的任务清单（创建时间正序）。 */
    public List<CronJob> listBySession(String sessionId) {
        return listWhere("session_id=?", sessionId);
    }

    /** 全量清单（设置页总览用）。 */
    public List<CronJob> listAll() {
        return listWhere("1=1", null);
    }

    private List<CronJob> listWhere(String where, Object arg) {
        String sql = "SELECT " + COLUMNS + " FROM cron_jobs WHERE " + where + " ORDER BY created_at";
        List<Map<String, Object>> rows = arg == null ? jdbc.queryForList(sql) : jdbc.queryForList(sql, arg);
        List<CronJob> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            out.add(mapRow(r));
        }
        return out;
    }

    /** 删除任务；返回是否删除了行。 */
    public boolean delete(String id) {
        return jdbc.update("DELETE FROM cron_jobs WHERE id=?", id) > 0;
    }

    /** 删除会话时级联清任务（AssistantRegistry.clearSession 同期调用亦可；此处供 controller 用）。 */
    public int deleteBySession(String sessionId) {
        return jdbc.update("DELETE FROM cron_jobs WHERE session_id=?", sessionId);
    }

    /** 展示视图（controller 用）。 */
    public Map<String, Object> toMap(CronJob j) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", j.id());
        m.put("name", j.name());
        m.put("scheduleSpec", j.scheduleSpec());
        m.put("sessionId", j.sessionId());
        m.put("prompt", j.prompt());
        m.put("taskType", j.taskType());
        m.put("modelId", j.modelId());
        m.put("enabled", j.enabled());
        m.put("lastRunAt", j.lastRunAt());
        m.put("lastStatus", j.lastStatus());
        m.put("lastError", j.lastError());
        m.put("createdAt", j.createdAt());
        return m;
    }
}
