package top.dddpeter.himate.llm;

import java.util.Set;

/**
 * 推理强度（reasoning effort）参数：前端会话级选择，经 ChatRequest 传入。
 * 仅 OpenAI 兼容协议生效（OpenAiChatRequestParameters.reasoningEffort）；Anthropic 档案忽略。
 */
public final class ReasoningEffort {

    private ReasoningEffort() {
    }

    /**
     * OpenAI 官方支持档位；其余值一律按未设置处理，避免未知值被上游拒绝。
     *
     * <p>{@code none} = 关闭思考（上游支持该值，实测 HTTP 200 且 reasoning_tokens 减半）；
     * {@code minimal} 是 OpenAI 之外的扩展档，网关侧同样接受。
     */
    private static final Set<String> ALLOWED = Set.of("none", "minimal", "low", "medium", "high");

    /** 合法档位归一化为小写返回，非法/空返回 null（=不设置，走模型默认）。 */
    public static String sanitize(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim().toLowerCase();
        return ALLOWED.contains(v) ? v : null;
    }

    /** 是否为合法档位（设置页保存前校验用；大小写不敏感）。 */
    public static boolean isAllowed(String value) {
        return value != null && ALLOWED.contains(value.trim().toLowerCase());
    }
}
