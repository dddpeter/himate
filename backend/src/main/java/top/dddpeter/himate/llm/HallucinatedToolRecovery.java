package top.dddpeter.himate.llm;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import lombok.extern.slf4j.Slf4j;

import java.util.Collection;
import java.util.Set;
import java.util.function.Function;

/**
 * 幻觉工具名纠偏（{@link ToolArgumentNormalizer} 的姊妹机制），两层防线：
 *
 * <p>① 主路径（零轮次成本）：出站垫片 {@link ToolArgumentNormalizer#normalizeResponse} 在
 * 框架解析/执行/落记忆之前，经 {@link #tryNormalizeName} 把幻觉工具名直接改写为真实名
 * （write_file→writeFile）——首次调用即按正确名执行，模型无感知，不消耗额外轮次。
 * 改写判据从严：仅当「原名不在内置目录 且 归一名在目录」才动手，合法原名、完全臆造名、
 * MCP 的 snake 原名一律不动（目录只含内置工具名；若 MCP 暴露与内置语义同名的 snake
 * 工具且模型本意调 MCP 版，会被改写到内置版——极小概率，接受并记录）。
 *
 * <p>② 兜底路径：hallucinatedToolNameStrategy 钩子（垫片未覆盖的链路）。框架约束：该钩子
 * 只能合成 ToolExecutionResultMessage、不能替模型执行，故返回纠正提示让模型下一轮自纠
 * （消耗一轮 round-trip，在 maxToolCallingRoundTrips 预算内）。默认策略是直接抛
 * RuntimeException 炸掉整条流式会话（write_file 事故根因），本策略将其降级为可自纠。
 */
@Slf4j
public final class HallucinatedToolRecovery {

    private HallucinatedToolRecovery() {
    }

    /** 内置工具名全局目录：出站垫片改写判据（仅并集增长；AssistantRegistry 构建 assistant 时注册）。 */
    private static volatile Set<String> knownNameCatalog = Set.of();

    /** 注册内置工具名全集（并集语义，构建期反射收集）。 */
    public static void registerKnownNames(Collection<String> names) {
        if (names == null || names.isEmpty()) {
            return;
        }
        synchronized (HallucinatedToolRecovery.class) {
            Set<String> merged = new java.util.HashSet<>(knownNameCatalog);
            merged.addAll(names);
            knownNameCatalog = Set.copyOf(merged);
        }
    }

    /**
     * 出站垫片改写判定：幻觉工具名 → 真实名；不改写时返回 null。
     * 合法原名（在目录内）、完全臆造名（归一后也不在目录内）一律返回 null。
     */
    public static String tryNormalizeName(String requested) {
        if (requested == null || requested.isBlank()) {
            return null;
        }
        Set<String> known = knownNameCatalog;
        if (known.contains(requested)) {
            return null;
        }
        String camel = snakeToCamel(requested);
        if (camel != null && known.contains(camel)) {
            return camel;
        }
        String snake = camelToSnake(requested);
        if (snake != null && known.contains(snake)) {
            return snake;
        }
        return null;
    }

    /** 幻觉工具名纠偏策略（兜底路径）；knownToolNames 为本轮注册的真实工具名全集。 */
    public static Function<ToolExecutionRequest, ToolExecutionResultMessage> strategy(
            Collection<String> knownToolNames) {
        Set<String> known = Set.copyOf(knownToolNames);
        return request -> {
            String requested = request.name();
            String camel = snakeToCamel(requested);
            if (camel != null && known.contains(camel)) {
                log.info("幻觉工具名纠偏: '{}' → '{}'", requested, camel);
                return ToolExecutionResultMessage.from(request, "工具 '" + requested + "' 不存在：本系统内置工具名"
                        + "使用驼峰命名（camelCase），正确的工具名是 '" + camel + "'。请立即用名称 '" + camel
                        + "' 重新发起工具调用，参数保持不变。");
            }
            String snake = camelToSnake(requested);
            if (snake != null && known.contains(snake)) {
                log.info("幻觉工具名纠偏: '{}' → '{}'", requested, snake);
                return ToolExecutionResultMessage.from(request, "工具 '" + requested + "' 不存在：正确的工具名是 '"
                        + snake + "'。请立即用名称 '" + snake + "' 重新发起工具调用，参数保持不变。");
            }
            log.warn("模型调用了不存在的工具 '{}'，已提示改用正确工具", requested);
            return ToolExecutionResultMessage.from(request, "工具 '" + requested + "' 不存在于本系统。"
                    + "请从本轮请求提供的工具列表中选择正确的工具名重试，或改用其他方式完成任务；不要臆造工具名。");
        };
    }

    /** snake_case → camelCase（write_file→writeFile、edit_file_batch→editFileBatch）；无下划线返回 null。 */
    static String snakeToCamel(String name) {
        if (name == null || name.indexOf('_') < 0) {
            return null;
        }
        StringBuilder sb = new StringBuilder(name.length());
        boolean upperNext = false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '_') {
                upperNext = true;
            } else if (upperNext) {
                sb.append(Character.toUpperCase(c));
                upperNext = false;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** camelCase → snake_case（browserNavigate→browser_navigate）；无大写字母返回 null。 */
    static String camelToSnake(String name) {
        if (name == null || name.chars().noneMatch(Character::isUpperCase)) {
            return null;
        }
        StringBuilder sb = new StringBuilder(name.length() + 4);
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isUpperCase(c)) {
                if (sb.length() > 0) {
                    sb.append('_');
                }
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
