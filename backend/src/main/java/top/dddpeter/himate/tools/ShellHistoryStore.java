package top.dddpeter.himate.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本地命令执行历史（SQLite {@code shell_history}，环形保留 N 条）。
 *
 * <p>只记命令、退出码、耗时、截断标记与结果首段，不落完整输出（避免库无限膨胀）。
 */
@Component
public class ShellHistoryStore {

    private static final Logger log = LoggerFactory.getLogger(ShellHistoryStore.class);
    /** 每条记录保留的结果摘要长度。 */
    private static final int SUMMARY_CHARS = 200;

    private final JdbcTemplate jdbc;
    private final ShellProperties properties;

    public ShellHistoryStore(JdbcTemplate jdbc, ShellProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    /** 追加一条记录并修剪环形长度。 */
    public void append(String command, String mode, int exitCode, long durationMs, boolean truncated, String summary) {
        try {
            String brief = summary == null ? "" : summary.length() > SUMMARY_CHARS
                    ? summary.substring(0, SUMMARY_CHARS) : summary;
            jdbc.update("""
                    INSERT INTO shell_history (command, mode, exit_code, duration_ms, truncated, summary, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)""",
                    command, mode, exitCode, durationMs, truncated ? 1 : 0, brief, System.currentTimeMillis());
            int limit = Math.max(1, properties.getHistoryLimit());
            jdbc.update("DELETE FROM shell_history WHERE id NOT IN"
                + " (SELECT id FROM shell_history ORDER BY id DESC LIMIT ?)", limit);
        } catch (Exception e) {
            log.warn("本地命令历史写入失败（不影响执行结果）: {}", e.getMessage());
        }
    }

    /** 清空执行历史（管理界面手动清理；返回删除条数）。 */
    public int clear() {
        try {
            return jdbc.update("DELETE FROM shell_history");
        } catch (Exception e) {
            log.warn("清空本地命令历史失败: {}", e.getMessage());
            return 0;
        }
    }

    /** 最近 N 条（倒序）。 */
    public List<Map<String, Object>> recent(int limit) {
        int safe = Math.max(1, Math.min(200, limit));
        return jdbc.query("""
                SELECT id, command, mode, exit_code, duration_ms, truncated, summary, created_at
                FROM shell_history ORDER BY id DESC LIMIT ?""",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getLong("id"));
                    m.put("command", rs.getString("command"));
                    m.put("mode", rs.getString("mode"));
                    m.put("exitCode", rs.getInt("exit_code"));
                    m.put("durationMs", rs.getLong("duration_ms"));
                    m.put("truncated", rs.getInt("truncated") == 1);
                    m.put("summary", rs.getString("summary"));
                    m.put("createdAt", rs.getLong("created_at"));
                    return m;
                }, safe);
    }
}
