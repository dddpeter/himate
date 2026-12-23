package top.dddpeter.himate.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * 用量统计落库与聚合（{@code llm_call_stats} / {@code tool_call_stats} 两张表）。
 *
 * <p>数据来源：
 * <ul>
 *   <li>{@code llm_call_stats}——{@code LlmCallLogListener}（挂载点 {@code ModelFactory}，
 *       正式模型每次 HTTP 调用一行，工具循环每一跳独立计数）：时间点、模型/档案/提供商/协议、
 *       思考开关与强度、耗时、输入/输出/缓存/思考 token、成败与错误摘要；</li>
 *   <li>{@code tool_call_stats}——{@code ToolCallStatsExecutor}（工具执行装饰器，
 *       内置与 MCP 全覆盖）：时间点、会话、工具名、MCP server（内置为 NULL）、耗时、成败。</li>
 * </ul>
 *
 * <p><b>容错哲学</b>（同 {@code AgentTurnStore}）：统计是旁路观测——所有写操作失败只记 warn
 * 不抛，绝不打断聊天/工具主链路；读操作失败返回空集合/空 Map，统计页面展示为「暂无数据」。
 *
 * <p><b>保留策略</b>：环形修剪，每表保留最近 {@link #KEEP_ROWS} 行；写入后按 1/16 概率
 * 触发修剪（本地个人应用写入频率下足够，避免每次 INSERT 都多一趟 DELETE）。
 *
 * <p>按天聚合用 SQLite {@code strftime(..., 'unixepoch', 'localtime')}——本机应用跟随系统时区。
 */
@Component
public class LlmUsageStatsStore {

    private static final Logger log = LoggerFactory.getLogger(LlmUsageStatsStore.class);

    /** 每表环形保留行数。5 万行对本库是零压力；超出即删最旧。 */
    static final int KEEP_ROWS = 50_000;
    /** 修剪触发概率分母：每次写 INSERT 成功后 1/16 概率跑一次 DELETE。 */
    private static final int PRUNE_ONE_IN = 16;
    /** 错误摘要落库长度。 */
    static final int MAX_ERROR = 300;
    /** 明细/排行默认上限。 */
    public static final int DEFAULT_LIMIT = 200;

    private final JdbcTemplate jdbc;
    /** 修剪触发的概率骰子（独立实例即可，无并发正确性要求）。 */
    private final java.util.random.RandomGenerator pruneDice = java.util.random.RandomGenerator.getDefault();

    public LlmUsageStatsStore(JdbcTemplate appJdbcTemplate) {
        this.jdbc = appJdbcTemplate;
    }

    // ==================== 写入（全部吞异常） ====================

    /**
     * 一行 LLM 调用统计的载入参数（聚合字段，避免 15 参方法）。语义同 {@code llm_call_stats} 列。
     */
    public record LlmCallRecord(String profileId, String provider, String protocol, String model,
                                boolean thinkingEnabled, String reasoningEffort, long durationMs,
                                Long inputTokens, Long outputTokens, Long cachedTokens,
                                Long reasoningTokens, Long totalTokens, boolean success, String error,
                                 String sessionId, String turnId, String traceId, String requestId) {
    }

    /**
     * 落一行 LLM 调用统计。token 值可 null（上游未返回时缺省，聚合 SUM 按 NULL 忽略）。
     */
    public void recordLlmCall(LlmCallRecord r) {
        try {
            jdbc.update("""
                    INSERT INTO llm_call_stats (ts, profile_id, provider, protocol, model, thinking_enabled,
                                                reasoning_effort, duration_ms, input_tokens, output_tokens,
                                                cached_tokens, reasoning_tokens, total_tokens, success, error,
                                                session_id, turn_id, trace_id, request_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    System.currentTimeMillis(), r.profileId(), r.provider(), r.protocol(), r.model(),
                    r.thinkingEnabled() ? 1 : 0, r.reasoningEffort(), Math.max(0, r.durationMs()),
                    r.inputTokens(), r.outputTokens(), r.cachedTokens(), r.reasoningTokens(),
                    r.totalTokens(), r.success() ? 1 : 0, clamp(r.error()),
                    r.sessionId(), r.turnId(), r.traceId(), r.requestId());
            maybePrune("llm_call_stats");
        } catch (Exception e) {
            log.warn("LLM 用量落库失败（不影响调用）: {}", e.getMessage());
        }
    }

    /**
     * 落一行工具调用统计。mcpServer 为 null 表示内置工具；durationMs 可 null（极端情况下起点丢失）。
     */
    public void recordToolCall(String sessionId, String toolName, String mcpServer,
                               Long durationMs, boolean success, String error) {
        try {
            jdbc.update("""
                    INSERT INTO tool_call_stats (ts, session_id, tool_name, mcp_server, duration_ms, success, error)
                    VALUES (?, ?, ?, ?, ?, ?, ?)""",
                    System.currentTimeMillis(), sessionId, toolName, mcpServer,
                    durationMs, success ? 1 : 0, clamp(error));
            maybePrune("tool_call_stats");
        } catch (Exception e) {
            log.warn("工具用量落库失败（不影响调用）: {}", e.getMessage());
        }
    }

    // ==================== 聚合查询 ====================

    /** 顶部指标卡（LLM + 工具各一组），一条 SQL 一组，key 含义见 controller 文档。 */
    public Map<String, Object> llmMetrics(long fromTs) {
        try {
            var rows = jdbc.queryForList("""
                    SELECT COUNT(*) AS calls,
                           COALESCE(SUM(CASE WHEN success = 0 THEN 1 ELSE 0 END), 0) AS fails,
                           COALESCE(SUM(input_tokens), 0)  AS in_tokens,
                           COALESCE(SUM(output_tokens), 0) AS out_tokens,
                           COALESCE(SUM(cached_tokens), 0) AS cached_tokens,
                           COALESCE(SUM(reasoning_tokens), 0) AS reasoning_tokens,
                           COALESCE(SUM(CASE WHEN thinking_enabled = 1 THEN 1 ELSE 0 END), 0) AS thinking_on,
                           COALESCE(AVG(duration_ms), 0)   AS avg_ms,
                           COALESCE(MAX(duration_ms), 0)   AS max_ms
                    FROM llm_call_stats WHERE ts >= ?""", fromTs);
            return rows.isEmpty() ? Map.of() : rows.get(0);
        } catch (Exception e) {
            log.warn("LLM 指标聚合失败: {}", e.getMessage());
            return Map.of();
        }
    }

    public Map<String, Object> toolMetrics(long fromTs) {
        try {
            var rows = jdbc.queryForList("""
                    SELECT COUNT(*) AS calls,
                           COALESCE(SUM(CASE WHEN success = 0 THEN 1 ELSE 0 END), 0) AS fails,
                           COALESCE(AVG(duration_ms), 0) AS avg_ms,
                           COALESCE(MAX(duration_ms), 0) AS max_ms
                    FROM tool_call_stats WHERE ts >= ?""", fromTs);
            return rows.isEmpty() ? Map.of() : rows.get(0);
        } catch (Exception e) {
            log.warn("工具指标聚合失败: {}", e.getMessage());
            return Map.of();
        }
    }

    /**
     * P95 耗时（最近邻秩法，{@code table} 仅限本类内部两张表名常量，非外部输入）。
     * 平均值容易被单次大请求拉偏，P95 更能反映「慢在常态」；无数据返回 null。
     */
    public Long llmP95Ms(long fromTs) {
        return p95MsOf("llm_call_stats", fromTs);
    }

    public Long toolP95Ms(long fromTs) {
        return p95MsOf("tool_call_stats", fromTs);
    }

    private Long p95MsOf(String table, long fromTs) {
        try {
            String where = " FROM " + table + " WHERE ts >= ? AND duration_ms IS NOT NULL";
            Integer count = jdbc.queryForObject("SELECT COUNT(*)" + where, Integer.class, fromTs);
            if (count == null || count == 0) {
                return null;
            }
            int rank = (int) Math.ceil(count * 0.95);
            int offset = Math.max(0, rank - 1);
            var rows = jdbc.queryForList("SELECT duration_ms" + where
                    + " ORDER BY duration_ms LIMIT 1 OFFSET ?", fromTs, offset);
            if (rows.isEmpty()) {
                return null;
            }
            Object v = rows.get(0).get("duration_ms");
            return v instanceof Number n ? n.longValue() : null;
        } catch (Exception e) {
            log.warn("P95 耗时查询失败: {}", e.getMessage());
            return null;
        }
    }

    /** LLM token 按天趋势（堆叠柱：输入/输出/缓存）。 */
    public List<Map<String, Object>> llmTrendByDay(long fromTs) {
        return groupRows("""
                SELECT strftime('%Y-%m-%d', ts / 1000, 'unixepoch', 'localtime') AS day,
                       COALESCE(SUM(input_tokens), 0)  AS in_tokens,
                       COALESCE(SUM(output_tokens), 0) AS out_tokens,
                       COALESCE(SUM(cached_tokens), 0) AS cached_tokens,
                       COUNT(*) AS calls
                FROM llm_call_stats WHERE ts >= ? GROUP BY day ORDER BY day""", "LLM 天趋势", fromTs);
    }

    /** 工具调用按天趋势。 */
    public List<Map<String, Object>> toolTrendByDay(long fromTs) {
        return groupRows("""
                SELECT strftime('%Y-%m-%d', ts / 1000, 'unixepoch', 'localtime') AS day,
                       COUNT(*) AS calls,
                       COALESCE(SUM(CASE WHEN success = 0 THEN 1 ELSE 0 END), 0) AS fails
                FROM tool_call_stats WHERE ts >= ? GROUP BY day ORDER BY day""", "工具天趋势", fromTs);
    }

    /** LLM token 按小时趋势（「今天」范围 = 最近 24 小时视图，评估 2026-12-11）：hour 为两位 00-23。 */
    public List<Map<String, Object>> llmTrendByHour(long fromTs) {
        return groupRows("""
                SELECT strftime('%H', ts / 1000, 'unixepoch', 'localtime') AS day,
                       COALESCE(SUM(input_tokens), 0)  AS in_tokens,
                       COALESCE(SUM(output_tokens), 0) AS out_tokens,
                       COALESCE(SUM(cached_tokens), 0) AS cached_tokens,
                       COUNT(*) AS calls
                FROM llm_call_stats WHERE ts >= ? GROUP BY day ORDER BY day""", "LLM 小时趋势", fromTs);
    }

    /** 工具调用按小时趋势（与 llmTrendByHour 同口径）。 */
    public List<Map<String, Object>> toolTrendByHour(long fromTs) {
        return groupRows("""
                SELECT strftime('%H', ts / 1000, 'unixepoch', 'localtime') AS day,
                       COUNT(*) AS calls,
                       COALESCE(SUM(CASE WHEN success = 0 THEN 1 ELSE 0 END), 0) AS fails
                FROM tool_call_stats WHERE ts >= ? GROUP BY day ORDER BY day""", "工具小时趋势", fromTs);
    }

    /** 按模型聚合（排行主数据）：调用数、token 三项、平均耗时、失败数。 */
    public List<Map<String, Object>> llmByModel(long fromTs, int limit) {
        return groupRows("""
                SELECT COALESCE(model, '(未知)') AS model,
                       COALESCE(provider, '')    AS provider,
                       COUNT(*) AS calls,
                       COALESCE(SUM(CASE WHEN success = 0 THEN 1 ELSE 0 END), 0) AS fails,
                       COALESCE(SUM(input_tokens), 0)  AS in_tokens,
                       COALESCE(SUM(output_tokens), 0) AS out_tokens,
                       COALESCE(SUM(cached_tokens), 0) AS cached_tokens,
                       COALESCE(AVG(duration_ms), 0)   AS avg_ms
                FROM llm_call_stats WHERE ts >= ?
                GROUP BY model, provider ORDER BY calls DESC LIMIT ?""", "模型聚合", fromTs, limit);
    }

    /** 按提供商聚合。 */
    public List<Map<String, Object>> llmByProvider(long fromTs) {
        return groupRows("""
                SELECT COALESCE(provider, '(未归属)') AS provider,
                       COUNT(*) AS calls,
                       COALESCE(SUM(input_tokens), 0)  AS in_tokens,
                       COALESCE(SUM(output_tokens), 0) AS out_tokens,
                       COALESCE(SUM(cached_tokens), 0) AS cached_tokens
                FROM llm_call_stats WHERE ts >= ?
                GROUP BY provider ORDER BY calls DESC""", "提供商聚合", fromTs);
    }

    /** 思考开关 × 强度分布（2 列都是分组键，effort NULL = 模型默认）。 */
    public List<Map<String, Object>> effortSplit(long fromTs) {
        return groupRows("""
                SELECT thinking_enabled AS thinking_on,
                       reasoning_effort AS effort,
                       COUNT(*) AS calls,
                       COALESCE(SUM(output_tokens), 0) AS out_tokens,
                       COALESCE(AVG(duration_ms), 0)   AS avg_ms
                FROM llm_call_stats WHERE ts >= ?
                GROUP BY thinking_enabled, reasoning_effort
                ORDER BY calls DESC""", "思考强度分布", fromTs);
    }

    /** 工具排行：名称 × MCP server，调用/失败/平均/最大耗时。 */
    public List<Map<String, Object>> toolRanking(long fromTs, int limit) {
        return groupRows("""
                SELECT tool_name AS tool,
                       mcp_server AS mcp_server,
                       COUNT(*) AS calls,
                       COALESCE(SUM(CASE WHEN success = 0 THEN 1 ELSE 0 END), 0) AS fails,
                       COALESCE(AVG(duration_ms), 0) AS avg_ms,
                       COALESCE(MAX(duration_ms), 0) AS max_ms,
                       COALESCE(SUM(duration_ms), 0) AS total_ms
                FROM tool_call_stats WHERE ts >= ?
                GROUP BY tool_name, mcp_server ORDER BY calls DESC LIMIT ?""", "工具排行", fromTs, limit);
    }

    /** MCP server 分布（内置工具不入组）。 */
    public List<Map<String, Object>> toolByServer(long fromTs) {
        return groupRows("""
                SELECT COALESCE(mcp_server, '(内置)') AS server,
                       COUNT(*) AS calls,
                       COALESCE(SUM(CASE WHEN success = 0 THEN 1 ELSE 0 END), 0) AS fails,
                       COALESCE(AVG(duration_ms), 0) AS avg_ms
                FROM tool_call_stats WHERE ts >= ?
                GROUP BY mcp_server ORDER BY calls DESC""", "server 分布", fromTs);
    }

    // ==================== 明细查询 ====================

    /** LLM 调用明细（时间倒序，分页）。 */
    public List<Map<String, Object>> llmCalls(long fromTs, int limit, int offset) {
        try {
            return jdbc.queryForList("""
                    SELECT ts, provider, protocol, model, thinking_enabled, reasoning_effort,
                           duration_ms, input_tokens, output_tokens, cached_tokens,
                           reasoning_tokens, total_tokens, success, error, session_id, turn_id
                    FROM llm_call_stats WHERE ts >= ?
                    ORDER BY ts DESC, id DESC LIMIT ? OFFSET ?""", fromTs, limit, offset);
        } catch (Exception e) {
            log.warn("LLM 明细查询失败: {}", e.getMessage());
            return List.of();
        }
    }

    /** 工具调用明细（时间倒序，分页）。 */
    public List<Map<String, Object>> toolCalls(long fromTs, int limit, int offset) {
        try {
            return jdbc.queryForList("""
                    SELECT ts, session_id, tool_name, mcp_server, duration_ms, success, error
                    FROM tool_call_stats WHERE ts >= ?
                    ORDER BY ts DESC, id DESC LIMIT ? OFFSET ?""", fromTs, limit, offset);
        } catch (Exception e) {
            log.warn("工具明细查询失败: {}", e.getMessage());
            return List.of();
        }
    }

    /** 最早数据时间点（「全部」范围的起点；无数据返回 null）。 */
    public Long earliestTs() {
        try {
            var rows = jdbc.queryForList("""
                    SELECT MIN(t) AS t FROM (
                        SELECT MIN(ts) AS t FROM llm_call_stats
                        UNION ALL
                        SELECT MIN(ts) AS t FROM tool_call_stats
                    ) WHERE t IS NOT NULL""");
            if (rows.isEmpty()) {
                return null;
            }
            Object v = rows.get(0).get("t");
            return v instanceof Number n ? n.longValue() : null;
        } catch (Exception e) {
            log.warn("最早数据点查询失败: {}", e.getMessage());
            return null;
        }
    }

    // ==================== 内部 ====================

    private List<Map<String, Object>> groupRows(String sql, String label, Object... args) {
        try {
            return jdbc.queryForList(sql, args);
        } catch (Exception e) {
            log.warn("统计聚合查询失败 {}: {}", label, e.getMessage());
            return List.of();
        }
    }

    /** 按概率触发环形修剪（写成功后调用；失败静默）。 */
    private void maybePrune(String table) {
        if (pruneDice.nextInt(PRUNE_ONE_IN) != 0) {
            return;
        }
        try {
            jdbc.update(("DELETE FROM %s WHERE id NOT IN "
                    + "(SELECT id FROM %s ORDER BY ts DESC, id DESC LIMIT %d)").formatted(table, table, KEEP_ROWS));
        } catch (Exception e) {
            log.debug("统计修剪失败 {}: {}", table, e.getMessage());
        }
    }

    private static String clamp(String text) {
        if (text == null) {
            return null;
        }
        String t = text.strip();
        return t.isEmpty() ? null : (t.length() > MAX_ERROR ? t.substring(0, MAX_ERROR) : t);
    }
}
