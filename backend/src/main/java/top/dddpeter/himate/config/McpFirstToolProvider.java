package top.dddpeter.himate.config;

import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.ToolService;
import top.dddpeter.himate.db.LlmUsageStatsStore;
import top.dddpeter.himate.hooks.HookService;
import top.dddpeter.himate.hooks.HookToolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MCP 优先的工具合并提供方：把内置工具与 MCP 工具合进同一个 ToolProvider 输出，
 * 同名时 MCP 版本胜出。
 *
 * <p>为什么不能沿用「builder.tools(...) 内置 + builder.toolProvider(...) MCP」两路注册：
 * langchain4j 在合并 ToolProvider 工具与静态工具时对重名直接抛
 * {@code IllegalConfigurationException("Duplicated definition for tool: ...")}——只要某个
 * MCP server 恰好提供与内置工具同名的工具，每次对话请求都会失败。这里改为单通道合并：
 * MCP 工具全部保留，内置工具中与 MCP 同名的剔除，从而同名工具在模型侧只看到 MCP 版本、
 * 调用时也只执行 MCP 版本。
 *
 * <p>例外（内置保护名单）：构造时可传入保护名单（如内置搜索 webSearch），名单内的内置工具
 * 与 MCP 同名时反向豁免——内置版本胜出、MCP 版本被剔除。来历：2026-12-10 定案「MCP 工具
 * 优先于内置的，但是搜索工具除外」——内置搜索带会话级预算守卫与无引擎降级指引，不希望被
 * MCP 版本顶掉。
 *
 * <p>热重载语义：本对象在 assistant 构建时创建并长期持有，每次 {@link #provideTools}} 都向 {@link McpManager} 取当前 provider，
 * MCP 重载后已缓存的 assistant 立即用上新工具集，无需逐出缓存。
 *
 * <p>内置工具对象在构造时一次性解析（{@link ToolService#findTools}，langchain4j
 * {@code @Internal} API，与 AiServices 内部解析路径相同；升级 langchain4j 时若该 API
 * 变动只需改本类）。
 */
public class McpFirstToolProvider implements ToolProvider {

    private static final Logger log = LoggerFactory.getLogger(McpFirstToolProvider.class);

    private final McpManager manager;

    /** 构造时解析好的内置工具（不可变；对象集合在 assistant 生命周期内固定）。 */
    private final List<AiServiceTool> builtinTools;

    /**
     * 内置保护名单：名单内名字与 MCP 同名冲突时内置版本胜出（MCP 版本剔除），
     * 与全局「MCP 优先」相反；空集合即维持纯 MCP 优先。
     */
    private final Set<String> protectedBuiltinNames;

    /** 工具统计落库（PLAN-USAGE-STATS）：内置工具包装时用；可为 null（测试）。 */
    private final LlmUsageStatsStore usageStatsStore;

    /** 教训观察记录器（PLAN-LESSON-PIPELINE）：可为 null（测试/观察关闭），null 时零包装。 */
    private final LessonObservationRecorder lessonRecorder;

    /** hook 编排（PLAN-HOOKS）：null 时 hook 层零包装（无配置/测试）。 */
    private final HookService hookService;

    /** 工具级超时毫秒（P1-3）：≤0 表示不设超时。 */
    private final long toolTimeoutMs;

    /**
     * 按工具名的超时覆盖（毫秒）：值为 null/≤0 时不覆盖，用全局 {@link #toolTimeoutMs}。
     *
     * <p>存在的理由（PLAN-WRITABLE-SUBAGENT 实机验证）：子代理派生类工具（Task /
     * spawnReadonlyAgent / spawnWritableAgent）内部自带更长的单路预算
     * （可写档 500s），而全局工具超时默认 120s——外层先把调用掐断，
     * 子代理的预算根本用不到（表现为「派子代理必超时」）。
     * 这是「内层预算 vs 外层包装」的层级问题：外层必须 ≥ 内层，否则内层预算形同虚设。
     */
    private final java.util.Map<String, Long> toolTimeoutOverrides;

    /**
     * 动态超时解析器（按工具名求外层预算毫秒）：优先于 {@link #toolTimeoutOverrides}。
     *
     * <p>为什么要动态：shell 单次执行上限是运行时可配的（{@code ShellSettings}，设置页改完下一轮即生效）。
     * 若把预算在 provider 构造时算死，用户改了上限但外层仍是旧值——「外层 < 内层」的老矛盾照旧，
     * 表现为工具调用被无端掐断、进程成孤儿继续跑。
     */
    private java.util.function.Function<String, Long> timeoutResolver;

    /** schema 遥测限频：memoryId → 上次汇总时间戳（毫秒）。 */
    private final java.util.concurrent.ConcurrentHashMap<Object, Long> lastSchemaLogAt =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 遥测汇总行最小间隔（毫秒）。 */
    static final long SCHEMA_LOG_INTERVAL_MS = 60_000;

    public McpFirstToolProvider(McpManager manager, List<Object> builtinToolObjects) {
        this(manager, builtinToolObjects, Set.of(), null, null, null);
    }

    public McpFirstToolProvider(McpManager manager, List<Object> builtinToolObjects,
            Set<String> protectedBuiltinNames) {
        this(manager, builtinToolObjects, protectedBuiltinNames, null, null, null);
    }

    public McpFirstToolProvider(McpManager manager, List<Object> builtinToolObjects,
            Set<String> protectedBuiltinNames, LlmUsageStatsStore usageStatsStore) {
        this(manager, builtinToolObjects, protectedBuiltinNames, usageStatsStore, null, null);
    }

    public McpFirstToolProvider(McpManager manager, List<Object> builtinToolObjects,
            Set<String> protectedBuiltinNames, LlmUsageStatsStore usageStatsStore,
            LessonObservationRecorder lessonRecorder) {
        this(manager, builtinToolObjects, protectedBuiltinNames, usageStatsStore, lessonRecorder, null);
    }

    public McpFirstToolProvider(McpManager manager, List<Object> builtinToolObjects,
            Set<String> protectedBuiltinNames, LlmUsageStatsStore usageStatsStore,
            LessonObservationRecorder lessonRecorder, HookService hookService) {
        this(manager, builtinToolObjects, protectedBuiltinNames, usageStatsStore, lessonRecorder, hookService, 0);
    }

    public McpFirstToolProvider(McpManager manager, List<Object> builtinToolObjects,
            Set<String> protectedBuiltinNames, LlmUsageStatsStore usageStatsStore,
            LessonObservationRecorder lessonRecorder, HookService hookService, long toolTimeoutMs) {
        this(manager, builtinToolObjects, protectedBuiltinNames, usageStatsStore, lessonRecorder,
                hookService, toolTimeoutMs, Map.of());
    }

    public McpFirstToolProvider(McpManager manager, List<Object> builtinToolObjects,
            Set<String> protectedBuiltinNames, LlmUsageStatsStore usageStatsStore,
            LessonObservationRecorder lessonRecorder, HookService hookService, long toolTimeoutMs,
            Map<String, Long> toolTimeoutOverrides) {
        this.manager = manager;
        this.protectedBuiltinNames = Set.copyOf(protectedBuiltinNames);
        this.usageStatsStore = usageStatsStore;
        this.lessonRecorder = lessonRecorder;
        this.toolTimeoutMs = toolTimeoutMs;
        this.hookService = hookService;
        this.toolTimeoutOverrides = toolTimeoutOverrides == null ? Map.of() : Map.copyOf(toolTimeoutOverrides);
        this.timeoutResolver = name -> null;
        this.builtinTools = builtinToolObjects.stream()
                .map(ToolService::findTools)
                .flatMap(List::stream)
                .toList();
        log.info("MCP 优先工具合并器就绪：内置工具 {} 个，保护名单 {}，超时覆盖 {} 项",
                builtinTools.size(), protectedBuiltinNames.isEmpty() ? "空" : protectedBuiltinNames,
                this.toolTimeoutOverrides.size());
    }

    /**
     * 带动态超时解析器的构造器：解析器按工具名实时给外层预算（可随时反映运行时配置变化）。
     *
     * <p>解析器返回 null 表示该工具走静态覆盖表 / 全局值。
     */
    public McpFirstToolProvider(McpManager manager, List<Object> builtinToolObjects,
            Set<String> protectedBuiltinNames, LlmUsageStatsStore usageStatsStore,
            LessonObservationRecorder lessonRecorder, HookService hookService, long toolTimeoutMs,
            Map<String, Long> toolTimeoutOverrides,
            java.util.function.Function<String, Long> timeoutResolver) {
        this(manager, builtinToolObjects, protectedBuiltinNames, usageStatsStore, lessonRecorder,
                hookService, toolTimeoutMs, toolTimeoutOverrides);
        this.timeoutResolver = timeoutResolver == null ? name -> null : timeoutResolver;
    }

    @Override
    public ToolProviderResult provideTools(ToolProviderRequest request) {
        List<AiServiceTool> tools = new ArrayList<>();
        ToolProvider current = manager.provider();
        if (current != null) {
            ToolProviderResult mcpResult = current.provideTools(request);
            if (mcpResult != null) {
                for (AiServiceTool tool : mcpResult.aiServiceTools()) {
                    // MCP 工具全部包四层（外→内）：hook 策略闸（PLAN-HOOKS，用户策略先于一切，
                    // 被拦截的调用不进内层——不计数、不观察、不执行）→ 教训观察（PLAN-LESSON-PIPELINE，
                    // 纯旁路不改行为）→ 重复调用熔断（2026-12-08 死循环事故，拦截优先于执行——熔断的
                    // 调用不产生真实网络开销）→ 失败守卫（异常/超时改写成带重试指引的结构化错误）。
                    tools.add(tool.toBuilder()
                            .toolExecutor(HookToolExecutor.over(hookService,
                                    LessonObservationRecorder.observe(lessonRecorder,
                                            new ToolRepetitionGuard(
                                                    new McpToolGuard(tool.name(),
                                                            timed(tool.name(), tool.toolExecutor()))))))
                            .build());
                }
            }
        }
        Set<String> mcpNames = new HashSet<>();
        tools.forEach(tool -> mcpNames.add(tool.name()));
        for (AiServiceTool builtin : builtinTools) {
            if (mcpNames.contains(builtin.name())) {
                if (protectedBuiltinNames.contains(builtin.name())) {
                    // 保护名单内的内置工具反向豁免：MCP 版本被剔除、内置版本胜出（搜索豁免）。
                    // 因 MCP 工具先行加入，需按名移除其包装版本再补内置版（内置版同样包熔断+统计）。
                    tools.removeIf(tool -> tool.name().equals(builtin.name()));
                    tools.add(builtin.toBuilder()
                            .toolExecutor(wrapBuiltin(builtin))
                            .build());
                    log.debug("工具 [{}] 属内置保护名单（如搜索豁免），MCP 同名版本被剔除", builtin.name());
                } else {
                    log.debug("工具 [{}] 同名冲突，MCP 版本优先，内置版本被遮蔽", builtin.name());
                }
                continue;
            }
            // 内置工具同样包重复调用熔断：死循环不分内外（事故样本正是内置 shell 工具）
            tools.add(builtin.toBuilder()
                    .toolExecutor(wrapBuiltin(builtin))
                    .build());
        }
        logSchemaChars(request, tools, mcpNames);
        return ToolProviderResult.builder().addAll(tools).build();
    }

    /**
     * 工具 schema 字符量遥测（出站 prompt 瘦身的测量先行——本方法只测量不裁剪）：
     * 单行 INFO 汇总 builtin/mcp 各来源序列化字符量与 total；每 memoryId 每 60s 最多一条，
     * 防流式高频刷屏。统计失败静默跳过（遥测不阻断聊天）。
     */
    private void logSchemaChars(ToolProviderRequest request, List<AiServiceTool> tools,
            Set<String> mcpNames) {
        try {
            Object memoryId = request.invocationContext() == null
                    ? null : request.invocationContext().chatMemoryId();
            long now = System.currentTimeMillis();
            if (memoryId != null) {
                Long last = lastSchemaLogAt.get(memoryId);
                if (last != null && now - last < SCHEMA_LOG_INTERVAL_MS) {
                    return;
                }
                lastSchemaLogAt.put(memoryId, now);
                // 防无界增长：超过 512 会话清理过期项（简单截断策略，遥测无精度要求）
                if (lastSchemaLogAt.size() > 512) {
                    lastSchemaLogAt.entrySet().removeIf(e -> now - e.getValue() > SCHEMA_LOG_INTERVAL_MS);
                }
            }
            int builtinChars = 0;
            int mcpChars = 0;
            java.util.List<String> mcpTop = new java.util.ArrayList<>();
            java.util.List<String> builtinTop = new java.util.ArrayList<>();
            for (AiServiceTool t : tools) {
                int n = specChars(t);
                if (mcpNames.contains(t.name())) {
                    mcpChars += n;
                    mcpTop.add(t.name() + ":" + n);
                } else {
                    builtinChars += n;
                    builtinTop.add(t.name() + ":" + n);
                }
            }
            int total = builtinChars + mcpChars;
            log.info("toolSchemaChars: builtin={} ({}个) mcp:{} total={} builtinTop={} mcpTop={}",
                    builtinChars, builtinTop.size(), mcpChars, total,
                    topN(builtinTop, 5), topN(mcpTop, 5));
        } catch (Exception e) {
            log.debug("工具 schema 遥测失败（忽略）: {}", e.getMessage());
        }
    }

    /** 按字符量倒序取前 N 个「工具名:字符数」项。 */
    private static String topN(java.util.List<String> items, int n) {
        return items.stream()
                .sorted((a, b) -> Integer.compare(
                        Integer.parseInt(b.substring(b.lastIndexOf(':') + 1)),
                        Integer.parseInt(a.substring(a.lastIndexOf(':') + 1))))
                .limit(n)
                .toList().toString();
    }

    /** 单工具规格序列化字符量（ToolSpecificationJsonUtils.toJson；失败按 0 计）。 */
    private int specChars(AiServiceTool tool) {
        try {
            return dev.langchain4j.internal.ToolSpecificationJsonUtils
                    .toJson(tool.toolSpecification()).length();
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 内置工具统一包装（外→内）：hook 策略闸（PLAN-HOOKS，null 时零开销直通）+
     * 教训观察（PLAN-LESSON-PIPELINE 纯旁路）+ 重复调用熔断 + 统计装饰器（PLAN-USAGE-STATS，
     * mcpServer=null）。
     * 统计在熔断内层：被熔断拦截的调用不产生真实执行，不计数；观察在熔断外层：熔断拦截的
     * 结构化错误文本也进观察——模型反复撞同一堵墙是教训的强信号；hook 在最外层：
     * 用户策略闸先于一切装饰，被 deny 的调用连统计都不产生。
     */
    private ToolExecutor wrapBuiltin(AiServiceTool builtin) {
        ToolExecutor inner = new ToolCallStatsExecutor(builtin.name(), null,
                timed(builtin.name(), builtin.toolExecutor()), usageStatsStore);
        return HookToolExecutor.over(hookService,
                LessonObservationRecorder.observe(lessonRecorder, new ToolRepetitionGuard(inner)));
    }

    /** P1-3 工具级超时：最内层包一层，超时改写成带换路指引的结构化错误（统计/熔断仍可见）。 */
    private ToolExecutor timed(String name, ToolExecutor raw) {
        return new ToolTimeoutExecutor(name, raw, timeoutFor(name));
    }

    /**
     * 取某工具的外层超时预算（毫秒）。
     *
     * <p>优先级：① 动态解析器（运行时可配的内层预算，如 shell 上限——外层必须 ≥ 它）；
     * ② 按名静态覆盖（子代理派生类工具要留足内层预算）；③ 全局值。
     *
     * <p>静态覆盖值必须<b>大于</b>全局值才生效——覆盖的本意是「给这个工具更长时间」，
     * 传更小的值是配置错误，按全局值处理（不静默把工具掐得更短）。
     * 动态解析器是「跟着内层走」，取值即最终外层预算（可小于全局值：那正是内层真的变短了）。
     */
    long timeoutFor(String toolName) {
        Long dynamic = timeoutResolver.apply(toolName);
        if (dynamic != null && dynamic > 0) {
            return dynamic;
        }
        Long override = toolTimeoutOverrides.get(toolName);
        if (override == null || override <= 0 || override <= toolTimeoutMs) {
            return toolTimeoutMs;
        }
        return override;
    }
}
