package top.dddpeter.himate.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * per-model 压缩参数覆盖（pi 的 getCompactionSettings(model) 口径）。
 * app_config 键 {@code agent.memory.compaction-overrides} 存 JSON：
 * <pre>{@code
 * { "agnes-3.0-flash": { "compactThresholdTokens": 60000, "keepRecentTokens": 12000 } }
 * }</pre>
 * 键为模型档案 id；全部字段可选，缺省字段沿用全局推导值（窗口 × 比例 / 兜底窗口 / 常量预算）。
 *
 * <p>解析失败返回 null（按无覆盖处理，不阻断压缩）；未知档案 id 同样回退全局默认。
 * 本 record 表示「单个档案」的覆盖值——外层按档案 id 的查找由读取方完成。
 */
public record CompactionOverrides(
        Double compactThresholdTokens,
        Double degradeCeilingTokens,
        Integer keepRecentTokens,
        Double foldGateTokens) {

    /** 单例：全空覆盖，等价于无覆盖。 */
    public static final CompactionOverrides EMPTY =
            new CompactionOverrides(null, null, null, null);

    public boolean isEmpty() {
        return compactThresholdTokens == null && degradeCeilingTokens == null
                && keepRecentTokens == null && foldGateTokens == null;
    }

    /**
     * 解析单个档案的覆盖 JSON；null/空串/空对象返回 null（无覆盖）。
     * 结构或类型非法时抛 IllegalArgumentException（调用方决定吞掉还是上报）。
     */
    public static CompactionOverrides parse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        ObjectMapper mapper = new ObjectMapper();
        JsonNode node;
        try {
            node = mapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException("压缩覆盖 JSON 非法: " + e.getMessage(), e);
        }
        if (node == null || !node.isObject() || node.isEmpty()) {
            return null;
        }
        return new CompactionOverrides(
                node.hasNonNull("compactThresholdTokens") ? node.get("compactThresholdTokens").asDouble() : null,
                node.hasNonNull("degradeCeilingTokens") ? node.get("degradeCeilingTokens").asDouble() : null,
                node.hasNonNull("keepRecentTokens") ? node.get("keepRecentTokens").asInt() : null,
                node.hasNonNull("foldGateTokens") ? node.get("foldGateTokens").asDouble() : null);
    }
}
