package top.dddpeter.himate.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.http.HttpMcpTransport;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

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
    /** 最近一次加载的 server 定义（自愈重建客户端时需要） */
    private volatile Map<String, McpServerLoader.ServerDef> lastDefs = Map.of();
    /** 每个 http/sse server 的连续健康失败计数（自愈阈值判定） */
    private final ConcurrentHashMap<String, Integer> healFailures = new ConcurrentHashMap<>();
    /** 每个 server 上次自愈重建时刻（去抖：同一 server 60s 内不重复重建） */
    private final ConcurrentHashMap<String, Long> lastRebuildAt = new ConcurrentHashMap<>();
    /** 自愈巡检调度器（单守护线程足够；探测本身是轻量 ping） */
    private final ScheduledExecutorService selfHealExecutor = Executors.newSingleThreadScheduledExecutor(
            r -> {
                Thread t = new Thread(r, "mcp-self-heal");
                t.setDaemon(true);
                return t;
            });

    public McpManager(ObjectMapper objectMapper, org.springframework.core.env.Environment env,
                      SubprocessEnv subprocessEnv) {
        this.loader = new McpServerLoader(objectMapper, env);
        this.subprocessEnv = subprocessEnv;
        this.snapshot = load();
        // 自愈巡检（真因：langchain4j 1.18-beta28 内置重连在 Streamable HTTP 回传 SSE 通道
        // 坏掉时同样超时失败——initialize 响应走同一坏通道，陷入 ping 超时→reconnect 超时
        // 死循环。确定性自愈：连续 ping 失败即整体重建客户端，新连接+新会话绕开坏通道）
        selfHealExecutor.scheduleWithFixedDelay(this::healCycle, 60, 60, TimeUnit.SECONDS);
    }

    /**
     * 自愈巡检：对快照里启用的 http/sse 客户端发 ping，连续失败 ≥2 次即整体重建该客户端。
     * langchain4j 内置 autoHealthCheck 与本巡检并行不冲突（ping 幂等）；本巡检的价值在于
     * 内置重连（triggerReconnection）自身也会卡在坏通道上，此时只有重建能救。
     */
    void healCycle() {
        try {
            Snapshot cur = snapshot;
            for (McpClient client : cur.clients().list()) {
                String name = keyOf(client);
                McpServerLoader.ServerDef def = lastDefs.get(name);
                if (def == null || !("http".equals(def.type()) || "sse".equals(def.type()))) {
                    continue;
                }
                try {
                    client.checkHealth();
                    healFailures.remove(name);
                } catch (Exception e) {
                    int failures = healFailures.merge(name, 1, Integer::sum);
                    log.warn("MCP 自愈巡检：[{}] 健康检查失败（连续 {} 次）: {}", name, failures,
                            describe(e));
                    if (failures >= 2) {
                        rebuildIfDue(name, def, failures);
                    }
                }
            }
        } catch (Exception e) {
            // 巡检自身异常绝不能杀掉调度线程
            log.warn("MCP 自愈巡检异常（忽略）: {}", e.getMessage());
        }
    }

    /** 取客户端 key（构建时传入的 server 名）。 */
    private static String keyOf(McpClient client) {
        return client.key();
    }

    /**
     * 整体重建单个客户端：新 transport + 新 initialize + 新会话，替换快照后关闭旧客户端。
     * 60s 去抖：看门狗若还在走老路（重建后立即又失败），避免每分钟都重建打爆服务端。
     */
    private synchronized void rebuildIfDue(String name, McpServerLoader.ServerDef def, int failures) {
        long now = System.currentTimeMillis();
        Long last = lastRebuildAt.get(name);
        if (last != null && now - last < 60_000L) {
            return;
        }
        lastRebuildAt.put(name, now);
        log.info("MCP 自愈：[{}] 连续 {} 次健康检查失败，整体重建客户端（新连接+新会话）", name, failures);
        try {
            McpClient fresh = buildClient(def);
            List<String> tools = listToolNames(fresh);
            Snapshot cur = snapshot;
            List<McpClient> newClients = new ArrayList<>();
            boolean replaced = false;
            for (McpClient old : cur.clients().list()) {
                newClients.add(matchesName(old, name) ? fresh : old);
                replaced = replaced || matchesName(old, name);
            }
            if (!replaced) {
                // 快照里已无此 server（期间被 reload 替换）：弃用新客户端，直接关闭
                try {
                    fresh.close();
                } catch (Exception ignored) {}
                return;
            }
            ToolProvider provider = McpToolProvider.builder()
                    .mcpClients(newClients)
                    .failIfOneServerFails(false)
                    .build();
            List<ServerStatus> newStatuses = cur.statuses().stream()
                    .map(s -> s.name().equals(name)
                            ? new ServerStatus(name, s.type(), s.url(), s.commandSummary(),
                                    true, true, tools.size(), tools,
                                    "自愈重建于 " + java.time.LocalTime.now()
                                            .withNano(0).toString(), s.source())
                            : s)
                    .toList();
            McpClient stale = cur.clients().list().stream()
                    .filter(c -> matchesName(c, name))
                    .findFirst().orElse(null);
            snapshot = new Snapshot(new McpClients(newClients), provider, newStatuses,
                    System.currentTimeMillis());
            healFailures.remove(name);
            if (stale != null) {
                try {
                    stale.close();
                } catch (Exception e) {
                    log.warn("MCP 自愈：旧客户端 [{}] 关闭异常（忽略）: {}", name, e.getMessage());
                }
            }
            log.info("MCP 自愈：[{}] 客户端已重建，工具 {} 个", name, tools.size());
        } catch (Exception e) {
            log.warn("MCP 自愈：[{}] 客户端重建失败（下轮巡检重试）: {}", name, describe(e));
        }
    }

    /** 客户端名匹配：key 即构建时传入的 server 名。 */
    private static boolean matchesName(McpClient client, String name) {
        return client != null && name.equals(client.key());
    }

    /** 重新加载配置（新增/修改 mcp.json 后调用）。返回本次的 server 状态列表。 */
    public synchronized List<ServerStatus> reload() {
        Snapshot next = load();
        Snapshot prev = snapshot;
        snapshot = next;
        // 重载即全量重建客户端（评审 P2-1）：同步清空自愈状态——pre-reload 的失败计数
        // 对同名健康客户端会触发一次多余重建；已删除 server 的条目则永久滞留
        healFailures.clear();
        lastRebuildAt.clear();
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
        selfHealExecutor.shutdownNow();
        snapshot.clients().close();
    }

    // ==================== 加载 ====================

    private Snapshot load() {
        LinkedHashMap<String, McpServerLoader.ServerDef> defs = loader.load();
        lastDefs = defs;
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
        // Streamable HTTP（type=http）：传输层换官方 MCP Java SDK——langchain4j-mcp beta28
        // 的响应回传 SSE 通道坏掉后内置重连无法自愈（EFF MCP 坏死事故根因），官方 SDK
        // 会话管理成熟。自愈巡检保留作双保险。
        if (!McpServerLoader.TYPE_STDIO.equals(def.type()) && !McpServerLoader.TYPE_SSE.equals(def.type())) {
            return new OfficialSdkMcpClient(def.name(), def.url(), "/mcp", def.timeout(),
                    def.headers());
        }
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
            default -> throw new IllegalStateException("不可达分支: " + def.type());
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
