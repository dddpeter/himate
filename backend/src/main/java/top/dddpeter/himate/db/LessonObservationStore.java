package top.dddpeter.himate.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 教训观察落库（{@code observations} 表，PLAN-LESSON-PIPELINE 阶段 1）。
 *
 * <p>零 LLM 捕获三类原始信号——工具报错（TOOL_ERROR）、用户纠正（USER_CORRECTION）、
 * 测试红信号（TEST_SIGNAL），由 {@code LessonObservationRecorder} 的三个挂点写入；
 * 「同签名后续成功」在原错误行上打 resolved 标志（错误→修复对是教训蒸馏的原材料，
 * 不补 RESOLVED 行）。表结构见 {@link DbConfig#initSchema}。
 *
 * <p><b>容错哲学</b>（同 {@code LlmUsageStatsStore}/{@code AgentTurnStore}）：观察是
 * 旁路——所有写操作失败只记 warn 不抛，绝不打断聊天/工具主链路；读操作失败返回
 * 空集合，蒸馏阶段展示为「暂无数据」。
 *
 * <p><b>保留策略</b>：30 天时间窗清理（教训原材料越老越没价值，与统计表的环形修剪
 * 口径不同）；写入后按 1/16 概率触发清理（本地个人应用写入频率下足够，避免每次
 * INSERT 都多一趟 DELETE）。
 */
@Component
public class LessonObservationStore {

    private static final Logger log = LoggerFactory.getLogger(LessonObservationStore.class);

    public static final String KIND_TOOL_ERROR = "TOOL_ERROR";
    public static final String KIND_USER_CORRECTION = "USER_CORRECTION";
    public static final String KIND_TEST_SIGNAL = "TEST_SIGNAL";

    /** 观察保留天数。 */
    static final int KEEP_DAYS = 30;
    /** 清理触发概率分母：INSERT 成功后 1/16 概率跑一次 DELETE。 */
    private static final int PRUNE_ONE_IN = 16;
    /** payload 落库长度上限。 */
    static final int MAX_PAYLOAD = 2000;

    private final JdbcTemplate jdbc;
    /** 清理触发的概率骰子（独立实例即可，无并发正确性要求）。 */
    private final java.util.random.RandomGenerator pruneDice = java.util.random.RandomGenerator.getDefault();

    public LessonObservationStore(JdbcTemplate appJdbcTemplate) {
        this.jdbc = appJdbcTemplate;
    }

    // ==================== 写入（全部吞异常） ====================

    /**
     * 落一条观察。turn_id 阶段 1 不落（装饰链只见 sessionId；阶段 2 蒸馏从 agent_turns
     * 按时间窗关联）。signature 是配对键（工具名+归一参数，口径同 ToolRepetitionGuard）。
     */
    public void record(String sessionId, String kind, String toolName, String signature, String payloadJson) {
        try {
            jdbc.update("""
                    INSERT INTO observations (ts, session_id, kind, tool_name, signature, payload_json)
                    VALUES (?, ?, ?, ?, ?, ?)""",
                    System.currentTimeMillis(), sessionId, kind, toolName, signature, clamp(payloadJson));
            maybePrune();
        } catch (Exception e) {
            log.warn("教训观察落库失败（不影响主链路）: kind={} session={} error={}",
                    kind, sessionId, e.getMessage());
        }
    }

    /**
     * 同 session 同签名<b>最新一条</b>未配对观察打 resolved=1（SQLite 的 UPDATE 不带 LIMIT，
     * 用子查询锁定行——见 himate 红线：不依赖可选编译开关）。返回配对行数（0=无待配对）。
     */
    public int markResolved(String sessionId, String signature) {
        try {
            return jdbc.update("""
                    UPDATE observations SET resolved = 1, pair_ts = ?
                    WHERE id = (SELECT id FROM observations
                                WHERE session_id = ? AND signature = ? AND resolved = 0
                                ORDER BY id DESC LIMIT 1)""",
                    System.currentTimeMillis(), sessionId, signature);
        } catch (Exception e) {
            log.warn("教训观察配对失败（不影响主链路）: session={} error={}", sessionId, e.getMessage());
            return 0;
        }
    }

    // ==================== 读取（失败返空） ====================

    /** 会话观察清单（蒸馏阶段输入，旧→新）。读失败返空集合。 */
    public List<Map<String, Object>> listBySession(String sessionId) {
        try {
            return jdbc.queryForList("SELECT * FROM observations WHERE session_id = ? ORDER BY id", sessionId);
        } catch (Exception e) {
            log.warn("教训观察读取失败（返空）: session={} error={}", sessionId, e.getMessage());
            return List.of();
        }
    }

    /** 会话观察条数（阶段 2 蒸馏触发条件 ≥3 的输入）。读失败返 0。 */
    public int countBySession(String sessionId) {
        try {
            Integer n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM observations WHERE session_id = ?", Integer.class, sessionId);
            return n == null ? 0 : n;
        } catch (Exception e) {
            log.warn("教训观察计数失败（返 0）: session={} error={}", sessionId, e.getMessage());
            return 0;
        }
    }

    /** 30 天前观察清理（写路径 1/16 概率触发；失败只 warn）。 */
    private void maybePrune() {
        if (pruneDice.nextInt(PRUNE_ONE_IN) != 0) {
            return;
        }
        try {
            int deleted = jdbc.update("DELETE FROM observations WHERE ts < ?",
                    System.currentTimeMillis() - KEEP_DAYS * 86_400_000L);
            if (deleted > 0) {
                log.info("清理 {} 天前教训观察 {} 行", KEEP_DAYS, deleted);
            }
        } catch (Exception e) {
            log.warn("教训观察清理失败（忽略）: {}", e.getMessage());
        }
    }

    private static String clamp(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > MAX_PAYLOAD ? s.substring(0, MAX_PAYLOAD) : s;
    }
}
