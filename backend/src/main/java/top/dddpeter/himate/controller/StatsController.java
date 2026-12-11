package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.db.LlmUsageStatsStore;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 用量统计 API（PLAN-USAGE-STATS）：聊天侧「统计」页面的数据出口。
 *
 * <ul>
 *   <li>{@code GET /stats/dashboard?days=7}——仪表盘一次拉齐：顶部指标（LLM/工具两组，含 P95 耗时）、
 *       token 按天趋势、模型/提供商聚合、思考开关与强度分布、工具排行与 server 分布、
 *       双维度最近明细；</li>
 *   <li>{@code GET /stats/llm-calls?days=7&limit=200&offset=0}——LLM 调用明细（时间倒序）；</li>
 *   <li>{@code GET /stats/tool-calls?days=7&limit=200&offset=0}——工具调用明细（时间倒序）。</li>
 * </ul>
 *
 * <p>时间范围：days 支持 1/7/30，其它数字按天折算，缺省 7；传 0 或 all 表示全部。
 * 数值统一经 {@link #num} 归一（SQLite 聚合返回 Integer/Long/Double 混合，前端统一收数字）。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class StatsController {

    private static final Logger log = LoggerFactory.getLogger(StatsController.class);

    private final LlmUsageStatsStore store;

    public StatsController(LlmUsageStatsStore store) {
        this.store = store;
    }

    /** 仪表盘聚合：一次请求拉齐统计页全部区块。 */
    @GetMapping("/stats/dashboard")
    public Map<String, Object> dashboard(@RequestParam(name = "days", defaultValue = "7") String days) {
        long from = fromTsOf(days);
        // 「今天」= 最近 24 小时：趋势图降粒度为按小时（评估 2026-12-11），其余区块口径不变
        boolean hourly = "1".equals(days == null ? "" : days.strip());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rangeDays", days);
        out.put("trendGranularity", hourly ? "hour" : "day");
        out.put("fromTs", from);
        out.put("earliestTs", store.earliestTs());
        out.put("llm", store.llmMetrics(from));
        out.put("tool", store.toolMetrics(from));
        out.put("llmP95Ms", store.llmP95Ms(from));
        out.put("toolP95Ms", store.toolP95Ms(from));
        out.put("llmTrend", hourly ? store.llmTrendByHour(from) : store.llmTrendByDay(from));
        out.put("toolTrend", hourly ? store.toolTrendByHour(from) : store.toolTrendByDay(from));
        out.put("byModel", store.llmByModel(from, 8));
        out.put("byProvider", store.llmByProvider(from));
        out.put("effortSplit", store.effortSplit(from));
        out.put("toolRanking", store.toolRanking(from, 12));
        out.put("toolByServer", store.toolByServer(from));
        out.put("recentLlm", store.llmCalls(from, 15, 0));
        out.put("recentTools", store.toolCalls(from, 15, 0));
        return out;
    }

    /** LLM 调用明细（分页）。 */
    @GetMapping("/stats/llm-calls")
    public Map<String, Object> llmCalls(@RequestParam(name = "days", defaultValue = "7") String days,
                                        @RequestParam(name = "limit", defaultValue = "200") int limit,
                                        @RequestParam(name = "offset", defaultValue = "0") int offset) {
        long from = fromTsOf(days);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", store.llmCalls(from, pageLimit(limit), Math.max(0, offset)));
        return out;
    }

    /** 工具调用明细（分页）。 */
    @GetMapping("/stats/tool-calls")
    public Map<String, Object> toolCalls(@RequestParam(name = "days", defaultValue = "7") String days,
                                         @RequestParam(name = "limit", defaultValue = "200") int limit,
                                         @RequestParam(name = "offset", defaultValue = "0") int offset) {
        long from = fromTsOf(days);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", store.toolCalls(from, pageLimit(limit), Math.max(0, offset)));
        return out;
    }

    // ==================== 内部 ====================

    /** days 参数 → 起始时间戳：1/7/30 常用档；0/all=全部（用最早数据点兜底）；异常值回退 7。 */
    private long fromTsOf(String days) {
        if (days == null || days.isBlank()) {
            return System.currentTimeMillis() - 7L * 24 * 3600 * 1000;
        }
        String t = days.strip().toLowerCase();
        if ("all".equals(t) || "0".equals(t)) {
            Long earliest = store.earliestTs();
            return earliest != null ? earliest : 0L;
        }
        try {
            long d = Long.parseLong(t);
            if (d <= 0) {
                Long earliest = store.earliestTs();
                return earliest != null ? earliest : 0L;
            }
            return System.currentTimeMillis() - Math.min(d, 3650) * 24L * 3600 * 1000;
        } catch (NumberFormatException e) {
            log.warn("days 参数非法，按 7 天处理: {}", days);
            return System.currentTimeMillis() - 7L * 24 * 3600 * 1000;
        }
    }

    private static int pageLimit(int limit) {
        return Math.max(1, Math.min(limit, 1000));
    }
}
