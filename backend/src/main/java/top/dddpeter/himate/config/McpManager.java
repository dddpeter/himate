package top.dddpeter.himate.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.http.HttpMcpTransport;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import dev.langchain4j.service.tool.ToolProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.runtime.SubprocessEnv;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 客户端管理器（PLAN-V3 R3）：持有当前生效的客户端集合与工具提供方，支持热重载。
 *
 * <p>传输类型三选一（按 mcp.json 条目 type）：http → StreamableHttpMcpTransport；
 * sse → HttpMcpTransport（旧版远程）；stdio → StdioMcpTransport 本地子进程
 * （环境由 {@link SubprocessEnv#forMcpStdio} 装配：完整用户环境 + 条目 env 覆盖，
 * envInherit=false 时仅极简基础环境 + env）。
 *
 * <p>热重载语义：{@link #reload()} 重新读取配置 → 建新客户端 → 原子替换快照 → 关闭旧客户端。
 * assistant 缓存里持有的是 {@link McpFirstToolProvider}（每链路创建一次的稳定对象），它每次调用
 * 都取当前 provider，因此重载后**已缓存的 assistant 也立即用上新工具**，无需逐出缓存。
 *
 * <p>单个 server 初始化失败不影响其余 server（与 McpToolProvider.failIfOneServerFails=false 一致）。
 */
@Component
public class McpManager implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(McpManager.class);

    /** 单个 server 的运行状态（管理界面展示用）。source 为定义来源文件；commandSummary 仅 stdio 有值。 */
    public record ServerStatus(String name, String type, String url, String commandSummary,
                               boolean enabled, boolean connected,
                               int toolCount, List<String> tools, String error, String source) {
    }

    /** 一次加载的不可变快照。 */
    private record Snapshot(McpClients clients, ToolProvider provider,
                            List<ServerStatus> statuses, long loadedAt) {
        static Snapshot empty() {
            return new Snapshot(new McpClients(List.of()), null, List.of(), System.currentTimeMillis());
        }
    }

    private final McpServerLoader loader;
    private final SubprocessEnv subprocessEnv;
    private volatile Snapshot snapshot;

    public McpManager(ObjectMapper objectMapper, org.springframework.core.env.Environment env,
                      SubprocessEnv subprocessEnv) {
        this.loader = new McpServerLoader(objectMapper, env);
        this.subprocessEnv = subprocessEnv;
        this.snapshot = load();
    }

    /** 重新加载配置（新增/修改 mcp.json 后调用）。返回本次的 server 状态列表。 */
    public synchronized List<ServerStatus> reload() {
        Snapshot next = load();
        Snapshot prev = snapshot;
        snapshot = next;
        // 先替换再关闭：避免重载瞬间工具不可用
        try {
            prev.clients().close();
        } catch (Exception e) {
            log.warn("旧 MCP 客户端关闭异常（忽略）: {}", e.getMessage());
        }
        log.info("MCP 重载完成：{} 个 server，{} 个客户端", next.statuses().size(), next.clients().list().size());
        return next.statuses();
    }

    /** 当前工具提供方（可能为 null：无启用的 server）。 */
    public ToolProvider provider() {
        return snapshot.provider();
    }

    /** 当前客户端集合（健康检查用）。 */
    public McpClients clients() {
        return snapshot.clients();
    }

    public List<ServerStatus> statuses() {
        return snapshot.statuses();
    }

    public long loadedAt() {
        return snapshot.loadedAt();
    }

    public Map<String, String> configPaths() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("user", loader.userConfigPath().toString());
        m.put("project", loader.projectConfigPath().toString());
        return m;
    }

    @Override
    public void close() {
        snapshot.clients().close();
    }

    // ==================== 加载 ====================

    private Snapshot load() {
        LinkedHashMap<String, McpServerLoader.ServerDef> defs = loader.load();
        List<McpClient> clients = new ArrayList<>();
        List<ServerStatus> statuses = new ArrayList<>();

        for (McpServerLoader.ServerDef def : defs.values()) {
            if (!def.enabled()) {
                log.info("MCP server [{}] 已禁用，跳过", def.name());
                statuses.add(new ServerStatus(def.name(), def.type(), def.url(), def.target(),
                        false, false, 0, List.of(), null, def.source()));
                continue;
            }
            try {
                McpClient client = buildClient(def);
                clients.add(client);
                List<String> tools = listToolNames(client);
                statuses.add(new ServerStatus(def.name(), def.type(), def.url(), def.target(),
                        true, true, tools.size(), tools, null, def.source()));
                log.info("MCP server [{}] 已加载 → {} (type={}, timeout={}s, tools={})",
                        def.name(), def.target(), def.type(), def.timeout().toSeconds(), tools.size());
            } catch (Exception e) {
                String msg = describe(e);
                statuses.add(new ServerStatus(def.name(), def.type(), def.url(), def.target(),
                        true, false, 0, List.of(), msg, def.source()));
                log.warn("MCP server [{}] 初始化失败，跳过: {}", def.name(), msg);
            }
        }

        ToolProvider provider = clients.isEmpty() ? null : McpToolProvider.builder()
                .mcpClients(clients)
                .failIfOneServerFails(false)
                .build();
        return new Snapshot(new McpClients(clients), provider, List.copyOf(statuses), System.currentTimeMillis());
    }

    /** 取最内层异常的可读描述：避免把整串 ExecutionException 包装层级直接怼到界面上。 */
    static String describe(Throwable e) {
        if (e == null) {
            return "未知错误";
        }
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String msg = root.getMessage();
        String type = root.getClass().getSimpleName();
        return (msg == null || msg.isBlank()) ? type : type + ": " + msg;
    }

    private static List<String> listToolNames(McpClient client) {
        try {
            return client.listTools().stream().map(t -> t.name()).toList();
        } catch (Exception e) {
            log.warn("MCP 工具清单拉取失败（不影响客户端可用）: {}", e.getMessage());
            return List.of();
        }
    }

    private McpClient buildClient(McpServerLoader.ServerDef def) {
        McpTransport transport = switch (def.type()) {
            case McpServerLoader.TYPE_STDIO -> StdioMcpTransport.builder()
                    .command(def.command())
                    .environment(subprocessEnv.forMcpStdio(def.env(), def.envInherit()))
                    .build();
            case McpServerLoader.TYPE_SSE -> {
                var builder = HttpMcpTransport.builder()
                        .sseUrl(def.url())
                        .timeout(def.timeout());
                if (!def.headers().isEmpty()) {
                    builder.customHeaders(def.headers());
                }
                yield builder.build();
            }
            default -> {
                var builder = StreamableHttpMcpTransport.builder()
                        .url(def.url())
                        .timeout(def.timeout());
                if (!def.headers().isEmpty()) {
                    builder.customHeaders(def.headers());
                }
                yield builder.build();
            }
        };
        return DefaultMcpClient.builder()
                .key(def.name())
                .protocolVersion("2025-11-25")
                .transport(transport)
                .toolExecutionTimeout(def.timeout())
                // 超时结果文本用私有标记：McpToolGuard 据此把 isError=false 的超时改写为显式错误
                .toolExecutionTimeoutErrorMessage(McpToolGuard.TIMEOUT_MARKER)
                .build();
    }
}
