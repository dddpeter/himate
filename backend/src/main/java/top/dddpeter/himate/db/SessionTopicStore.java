package top.dddpeter.himate.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话主题轨迹存取（PLAN-TOPIC-TIMELINE）。
 *
 * <p>一行 = 会话里的一段主题。同一主题延续时只更新末行的 {@code end_turn/end_at}，
 * 真正换题才追加新行（seq 会话内递增）。时间轴上的「主题变化」因此等价于行与行之间的转移，
 * 不需要额外存转移记录。
 *
 * <p>写入语义刻意做成「追加或延长」而非「每轮一行」：对话里多数轮次仍在同一主题上，
 * 逐轮落行会让时间轴退化成一堆重复节点，也白占空间。
 */
@Component
public class SessionTopicStore {

    private static final Logger log = LoggerFactory.getLogger(SessionTopicStore.class);

    /** 主题名钳制长度（LLM 正常输出远短于此，超长说明跑偏）。 */
    public static final int MAX_LABEL_LEN = 24;

    private final JdbcTemplate jdbc;

    public SessionTopicStore(JdbcTemplate appJdbcTemplate) {
        this.jdbc = appJdbcTemplate;
    }

    /**
     * 记录一轮的主题判定结果。
     *
     * @param sessionId 会话 id
     * @param label     本轮主题名（已由 service 清洗）
     * @param turnNo    回合号（会话内第几轮用户消息，1 起）
     * @param at        时刻 epoch ms
     * @return true=起了新的一段（发生了话题转移）；false=延续既有主题
     */
    public boolean appendOrExtend(String sessionId, String label, int turnNo, long at) {
        String clean = clampLabel(label);
        if (sessionId == null || sessionId.isBlank() || clean.isEmpty()) {
            return false;
        }
        Map<String, Object> last = lastTopic(sessionId);
        if (last == null) {
            insert(sessionId, 1, clean, turnNo, turnNo, at, at);
            return true;
        }
        if (clean.equals(String.valueOf(last.get("label")))) {
            // 同一主题：只把区间延长到本轮，不起新行
            jdbc.update("UPDATE session_topics SET end_turn = ?, end_at = ? "
                    + "WHERE session_id = ? AND seq = ?", turnNo, at, sessionId, last.get("seq"));
            return false;
        }
        insert(sessionId, ((Number) last.get("seq")).intValue() + 1, clean, turnNo, turnNo, at, at);
        return true;
    }

    /** 会话的全部主题段（按 seq 升序）。历史会话没有数据时返回空列表，不做回填。 */
    public List<Map<String, Object>> list(String sessionId) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (sessionId == null || sessionId.isBlank()) {
            return out;
        }
        try {
            for (Map<String, Object> row : jdbc.queryForList(
                    "SELECT seq, label, start_turn, end_turn, start_at, end_at FROM session_topics "
                            + "WHERE session_id = ? ORDER BY seq ASC", sessionId)) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("seq", row.get("seq"));
                item.put("label", row.get("label"));
                item.put("startTurn", row.get("start_turn"));
                item.put("endTurn", row.get("end_turn"));
                item.put("startAt", row.get("start_at"));
                item.put("endAt", row.get("end_at"));
                out.add(item);
            }
        } catch (DataAccessException e) {
            // 表缺失（精简部署/早期启动）按「无轨迹」处理，不阻断接口
            log.debug("主题轨迹读取失败（按空处理）: sessionId={} {}", sessionId, e.getMessage());
        }
        return out;
    }

    /** 当前主题名（无轨迹返回 null）——判定漂移时要拿它当参照。 */
    public String currentLabel(String sessionId) {
        Map<String, Object> last = lastTopic(sessionId);
        return last == null ? null : String.valueOf(last.get("label"));
    }

    /** 删除会话的主题轨迹（会话删除时联动清理）。 */
    public void delete(String sessionId) {
        try {
            jdbc.update("DELETE FROM session_topics WHERE session_id = ?", sessionId);
        } catch (DataAccessException e) {
            log.debug("主题轨迹删除失败（忽略）: sessionId={} {}", sessionId, e.getMessage());
        }
    }

    private Map<String, Object> lastTopic(String sessionId) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT seq, label, start_turn, end_turn, start_at, end_at FROM session_topics "
                            + "WHERE session_id = ? ORDER BY seq DESC LIMIT 1", sessionId);
            return rows.isEmpty() ? null : rows.get(0);
        } catch (DataAccessException e) {
            log.debug("主题末行读取失败（按无处理）: sessionId={} {}", sessionId, e.getMessage());
            return null;
        }
    }

    private void insert(String sessionId, int seq, String label, int startTurn, int endTurn,
                        long startAt, long endAt) {
        jdbc.update("INSERT INTO session_topics "
                        + "(session_id, seq, label, start_turn, end_turn, start_at, end_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                sessionId, seq, label, startTurn, endTurn, startAt, endAt);
    }

    /** 主题名清洗：压空白 + 截断（纯函数，供单测）。 */
    static String clampLabel(String label) {
        if (label == null) {
            return "";
        }
        String s = label.replaceAll("\\s+", " ").trim();
        return s.length() > MAX_LABEL_LEN ? s.substring(0, MAX_LABEL_LEN) : s;
    }
}
