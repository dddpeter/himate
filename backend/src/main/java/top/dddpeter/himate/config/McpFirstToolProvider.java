package top.dddpeter.himate.config;

import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.ToolService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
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

    public McpFirstToolProvider(McpManager manager, List<Object> builtinToolObjects) {
        this.manager = manager;
        this.builtinTools = builtinToolObjects.stream()
                .map(ToolService::findTools)
                .flatMap(List::stream)
                .toList();
        log.info("MCP 优先工具合并器就绪：内置工具 {} 个", builtinTools.size());
    }

    @Override
    public ToolProviderResult provideTools(ToolProviderRequest request) {
        List<AiServiceTool> tools = new ArrayList<>();
        ToolProvider current = manager.provider();
        if (current != null) {
            ToolProviderResult mcpResult = current.provideTools(request);
            if (mcpResult != null) {
                for (AiServiceTool tool : mcpResult.aiServiceTools()) {
                    // MCP 工具全部包两层：外层重复调用熔断（2026-12-08 死循环事故，拦截优先于
                    // 执行——熔断的调用不产生真实网络开销），内层失败守卫（异常/超时改写成带
                    // 重试指引的结构化错误）。见各自类注释。
                    tools.add(tool.toBuilder()
                            .toolExecutor(new ToolRepetitionGuard(
                                    new McpToolGuard(tool.name(), tool.toolExecutor())))
                            .build());
                }
            }
        }
        Set<String> mcpNames = new HashSet<>();
        tools.forEach(tool -> mcpNames.add(tool.name()));
        for (AiServiceTool builtin : builtinTools) {
            if (mcpNames.contains(builtin.name())) {
                log.debug("工具 [{}] 同名冲突，MCP 版本优先，内置版本被遮蔽", builtin.name());
                continue;
            }
            // 内置工具同样包重复调用熔断：死循环不分内外（事故样本正是内置 shell 工具）
            tools.add(builtin.toBuilder()
                    .toolExecutor(new ToolRepetitionGuard(builtin.toolExecutor()))
                    .build());
        }
        return ToolProviderResult.builder().addAll(tools).build();
    }
}
