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

    /**
     * 模型感知归一（P2-2）：按目标模型名调整档位，返回 null = 不发送（走模型默认）。
     *
     * <p>模型感知归一（P2-2）：按目标模型名调整档位。
     * DeepSeek（模型名含 {@code deepseek}）：官方口径
     * （api-docs.deepseek.com/guides/thinking_mode），OpenAI 格式 {@code reasoning_effort}
     * 支持 low/high/max，官方自行归一 minimal→low、medium→high，透传即可；
     * {@code none} 不支持——关思考需 extra_body 的 {@code thinking:{type:disabled}}，
     * langchain4j 不透传该参数，故降级为不发送（模型默认开思考、effort=high），
     * 优于发送未知值被上游拒绝。
     * GLM 版本 ≥5.3（模型名含 {@code glm-<版本>}）：5.3 起取值域仅 low/high/max、无关闭档，
     * none 档降级为 low（关思考的最低档）；GLM-5.2 及更早版本认 none，透传不动。
     * MiniMax M3.1 Flash（模型名含 minimax + m3.1）：思考无法关闭（错误码 2013），
     * 取值域 low/medium/high/xhigh/max，{@code none}/{@code minimal} 直接 HTTP 400；
     * 且省略 effort 默认 max（最重档），故不能降级为不发送——none/minimal 一律映射为
     * low（最低档）。M3 及更早型号支持 adaptive/disabled，不匹配、透传不动。
     */
    public static String forModel(String effort, String modelName) {
        if (effort == null || modelName == null) {
            return effort;
        }
        String m = modelName.toLowerCase();
        if ("none".equals(effort)) {
            if (m.contains("deepseek")) {
                return null;
            }
            if (glmVersionAtLeast(m, 5, 3)) {
                return "low";
            }
        }
        if (isMiniMaxM31Flash(m) && ("none".equals(effort) || "minimal".equals(effort))) {
            return "low";
        }
        return effort;
    }

    /**
     * 模型名是否为 MiniMax M3.1 Flash（大小写已归一）。
     * 匹配 {@code minimax-m3.1-flash} / {@code minimax-m3.1-flash-preview} 等写法（含网关前缀）；
     * 只认 m3.1——M3 支持关闭思考，不命中不误伤。
     */
    private static boolean isMiniMaxM31Flash(String lowerName) {
        return lowerName.contains("minimax") && lowerName.matches(".*m3\\.1.*");
    }

    /**
     * 模型名是否为 GLM 且版本 ≥ major.minor（大小写已归一）。
     * 匹配 {@code glm-5.3} / {@code glm5.3} / {@code glm-6} 等写法（含网关前缀）；
     * 版本号解析失败（非 GLM 或无版本）返回 false——不误伤未知模型。
     */
    private static boolean glmVersionAtLeast(String lowerName, int major, int minor) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("glm[-_]?(\\d+)(?:\\.(\\d+))?")
                .matcher(lowerName);
        if (!matcher.find()) {
            return false;
        }
        int maj = Integer.parseInt(matcher.group(1));
        int min = matcher.group(2) == null ? 0 : Integer.parseInt(matcher.group(2));
        return maj > major || (maj == major && min >= minor);
    }
}
