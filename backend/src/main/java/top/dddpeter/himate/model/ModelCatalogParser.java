package top.dddpeter.himate.model;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * OpenAI 兼容端点 {@code GET /models} 单条模型条目的字段解析。
 *
 * <p>各家网关对「上下文窗口」「最大输出」的字段命名并不统一，这里按常见别名依次探测，
 * 命中第一个有效值即返回；都没有则返回 null（调用方应保留空值、由用户在设置里手填，
 * 而不是猜测一个数——猜错会让上下文比例展示与自动压缩阈值失真）。
 */
public final class ModelCatalogParser {

    /** 上下文窗口字段别名（按优先级）。 */
    private static final String[] CONTEXT_FIELDS = {
            "context_length", "context_window", "max_context_length",
            "max_input_tokens", "max_context_tokens", "input_token_limit",
    };

    /** 最大输出字段别名（按优先级）。 */
    private static final String[] OUTPUT_FIELDS = {
            "max_output_tokens", "max_completion_tokens", "max_tokens",
            "output_token_limit", "max_response_tokens",
    };

    private ModelCatalogParser() {
    }

    /** 上下文窗口（tokens）；字段缺失或非正数返回 null。 */
    public static Long contextWindow(JsonNode node) {
        return firstPositive(node, CONTEXT_FIELDS);
    }

    /** 最大输出（tokens）；字段缺失或非正数返回 null。 */
    public static Long maxOutputTokens(JsonNode node) {
        return firstPositive(node, OUTPUT_FIELDS);
    }

    private static Long firstPositive(JsonNode node, String[] fields) {
        if (node == null) {
            return null;
        }
        for (String field : fields) {
            JsonNode v = node.get(field);
            if (v == null || v.isNull()) {
                continue;
            }
            long n = v.asLong(0);
            if (n > 0) {
                return n;
            }
        }
        return null;
    }
}
