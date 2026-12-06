package top.dddpeter.himate.config;

import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import org.springframework.stereotype.Component;

/**
 * MCP 工具的动态委托层（PLAN-V3 R3）。
 *
 * <p>AiServices 构建时会捕获 toolProvider 引用；若直接注入 {@code McpToolProvider}，
 * 热重载换了 provider 后已缓存的 assistant 仍指向旧对象。这里注册一个稳定 bean，
 * 每次 provideTools 都向 {@link McpManager} 取当前 provider，从而让重载对所有会话即时生效。
 */
@Component
public class DelegatingMcpToolProvider implements ToolProvider {

    private final McpManager manager;

    public DelegatingMcpToolProvider(McpManager manager) {
        this.manager = manager;
    }

    @Override
    public ToolProviderResult provideTools(ToolProviderRequest request) {
        ToolProvider current = manager.provider();
        if (current == null) {
            return ToolProviderResult.builder().build();
        }
        return current.provideTools(request);
    }
}
