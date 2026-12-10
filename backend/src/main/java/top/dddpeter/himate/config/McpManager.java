package top.dddpeter.himate.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.McpTransport;
import dev.langchain4j.mcp.client.transport.http.HttpMcpTransport;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.LlmUsageStatsStore;
import top.dddpeter.himate.runtime.SubprocessEnv;

import java.net.URI;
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

    /** 一次加载的不可变快照（包内可见：测试直接构造初始快照用）。 */
    record Snapshot(McpClients clients, ToolProvider provider,
                    List<ServerStatus> statuses, long loadedAt) {
        static Snapshot empty() {
            return new Snapshot(new McpClients(List.of()), null, List.of(), System.currentTimeMillis());
        }
    }

    private final McpServerLoader loader;
    private final SubprocessEnv subprocessEnv;
    /** 工具统计落库（PLAN-USAGE-STATS）：MCP 工具在 provider 构建时包统计层；可为 null（测试）。 */
    private final LlmUsageStatsStore usageStatsStore;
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

    @Autowired
    public McpManager(ObjectMapper objectMapper, org.springframework.core.env.Environment env,
                      SubprocessEnv subprocessEnv, LlmUsageStatsStore usageStatsStore) {
        this.loader = new McpServerLoader(objectMapper, env);
        this.subprocessEnv = subprocessEnv;
        this.usageStatsStore = usageStatsStore;
        this.snapshot = load();
        // 自愈巡检（真因：langchain4j 1.18-beta28 内置重连在 Streamable HTTP 回传 SSE 通道
        // 坏掉时同样超时失败——initialize 响应走同一坏通道，陷入 ping 超时→reconnect 超时
        // 死循环。确定性自愈：连续 ping 失败即整体重建客户端，新连接+新会话绕开坏通道）
        selfHealExecutor.scheduleWithFixedDelay(this::healCycle, 60, 60, TimeUnit.SECONDS);
    }

    /** 包内测试专用：跳过真实配置加载与自愈调度，直接给定初始快照。 */
    McpManager(Snapshot initial) {
        this.loader = null;
        this.subprocessEnv = null;
        this.usageStatsStore = null;
        this.snapshot = initial;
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
            ToolProvider provider = providerOf(newClients);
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

    // ==================== 定向启停（禁用/删除/单个启用不再全量重建） ====================
    // 事故背景（2026-12-08）：启停/删除走全量 reload()，在请求线程里重建所有客户端——
    // npx 冷启动 2s+、单个坏 server 最多超时 60s，且 reload 是 synchronized，
    // 并发请求全部在锁后排队，界面表现为「点了没反应、页面卡顿」。
    // 语义：启停/删除只影响目标 server；全量重建仅保留给「重新加载」按钮与多条目导入。

    /**
     * 定向禁用：摘除该 server 的客户端，状态条目改为已禁用（卡片保留，可再启用），其余客户端不动。
     * 旧客户端异步关闭（stdio 进程销毁/http 关闭都可能慢，绝不阻塞请求）；不在运行集合时幂等。
     *
     * @return 禁用后的状态条目（原本就不存在时为 null）
     */
    public synchronized ServerStatus disableOne(String name) {
        Snapshot cur = snapshot;
        List<McpClient> all = cur.clients().list();
        McpClient dropped = all.stream().filter(c -> matchesName(c, name)).findFirst().orElse(null);
        ServerStatus prev = cur.statuses().stream().filter(s -> s.name().equals(name)).findFirst().orElse(null);
        if (dropped == null && (prev == null || !prev.enabled())) {
            return prev;
        }
        List<McpClient> kept = all.stream().filter(c -> !matchesName(c, name)).toList();
        ServerStatus status = prev == null ? null
                : new ServerStatus(prev.name(), prev.type(), prev.url(), prev.commandSummary(),
                        false, false, 0, List.of(), null, prev.source());
        List<ServerStatus> statuses = prev == null ? cur.statuses()
                : cur.statuses().stream().map(s -> s.name().equals(name) ? status : s).toList();
        snapshot = new Snapshot(new McpClients(kept), providerOf(kept), statuses,
                System.currentTimeMillis());
        healFailures.remove(name);
        lastRebuildAt.remove(name);
        closeAsyncQuietly(name, dropped);
        log.info("MCP server [{}] 已禁用（其余 {} 个客户端不受影响）", name, kept.size());
        return status;
    }

    /**
     * 定向启用：重读配置取最新定义，只为该 server 建客户端并入快照，其余客户端不动。
     * 建连耗时上限为该 server 自身 timeout（卡片上的等待即反馈）；初始化失败不抛——
     * 返回 connected=false + error 的状态，由界面红点展示。同名客户端健康运行时幂等返回现状。
     *
     * @return 启用后的状态条目
     * @throws IllegalStateException 配置中已无该 server 定义
     */
    public synchronized ServerStatus enableOne(String name) {
        LinkedHashMap<String, McpServerLoader.ServerDef> defs = loader.load();
        lastDefs = defs;
        McpServerLoader.ServerDef def = defs.get(name);
        if (def == null) {
            throw new IllegalStateException("配置中未找到 server「" + name + "」");
        }
        Snapshot cur = snapshot;
        ServerStatus existing = cur.statuses().stream()
                .filter(s -> s.name().equals(name)).findFirst().orElse(null);
        boolean healthyRunning = existing != null && existing.enabled() && existing.connected()
                && cur.clients().list().stream().anyMatch(c -> matchesName(c, name));
        if (healthyRunning) {
            return existing;
        }
        List<McpClient> clients = new ArrayList<>(cur.clients().list().stream()
                .filter(c -> !matchesName(c, name)).toList());
        McpClient stale = cur.clients().list().stream()
                .filter(c -> matchesName(c, name)).findFirst().orElse(null);
        BuiltStatus built = buildStatusFor(def);
        final ServerStatus status = built.status();
        if (built.client() != null) {
            clients.add(built.client());
        }
        boolean present = existing != null;
        List<ServerStatus> statuses = present
                ? cur.statuses().stream().map(s -> s.name().equals(name) ? status : s).toList()
                : append(cur.statuses(), status);
        snapshot = new Snapshot(new McpClients(List.copyOf(clients)), providerOf(clients), statuses,
                System.currentTimeMillis());
        healFailures.remove(name);
        lastRebuildAt.remove(name);
        closeAsyncQuietly(name, stale);
        return status;
    }

    /**
     * 彻底移除（删除配置后调用）：客户端与状态条目一并出快照，其余客户端不动。
     * 与 {@link #disableOne} 的区别：不留已禁用的状态卡片。不存在时幂等。
     */
    public synchronized void removeServer(String name) {
        Snapshot cur = snapshot;
        List<McpClient> all = cur.clients().list();
        McpClient dropped = all.stream().filter(c -> matchesName(c, name)).findFirst().orElse(null);
        boolean hadStatus = cur.statuses().stream().anyMatch(s -> s.name().equals(name));
        if (dropped == null && !hadStatus) {
            return;
        }
        List<McpClient> kept = all.stream().filter(c -> !matchesName(c, name)).toList();
        List<ServerStatus> statuses = cur.statuses().stream()
                .filter(s -> !s.name().equals(name)).toList();
        snapshot = new Snapshot(new McpClients(kept), providerOf(kept), statuses,
                System.currentTimeMillis());
        healFailures.remove(name);
        lastRebuildAt.remove(name);
        closeAsyncQuietly(name, dropped);
        log.info("MCP server [{}] 已从运行集合移除（其余 {} 个客户端不受影响）", name, kept.size());
    }

    /** 定向启停的构建产物：状态 + 建连成功时的新客户端（失败/禁用时为 null）。 */
    private record BuiltStatus(ServerStatus status, McpClient client) {
    }

    /** 为单个定义建客户端并生成状态；不动快照。初始化失败不抛，返回 connected=false + error。 */
    private BuiltStatus buildStatusFor(McpServerLoader.ServerDef def) {
        if (!def.enabled()) {
            // 竞态兜底：合并后定义仍是禁用（如另一层级同名覆盖）→ 不建客户端
            return new BuiltStatus(new ServerStatus(def.name(), def.type(), def.url(), def.target(),
                    false, false, 0, List.of(), null, def.source()), null);
        }
        try {
            McpClient fresh = buildClient(def);
            List<String> tools = listToolNames(fresh);
            log.info("MCP server [{}] 已启用并加载 → {} (tools={})", def.name(), def.target(), tools.size());
            return new BuiltStatus(new ServerStatus(def.name(), def.type(), def.url(), def.target(),
                    true, true, tools.size(), tools, null, def.source()), fresh);
        } catch (Exception e) {
            log.warn("MCP server [{}] 启用后初始化失败: {}", def.name(), describe(e));
            return new BuiltStatus(new ServerStatus(def.name(), def.type(), def.url(), def.target(),
                    true, false, 0, List.of(), describe(e), def.source()), null);
        }
    }

    /**
     * 带 server 归属的工具提供方（PLAN-USAGE-STATS）：逐 client 单独取工具并包统计装饰器
     * （{@link ToolCallStatsExecutor}，MCP server 名只有这里知道——langchain4j 的多 client
     * {@code McpToolProvider} 不暴露归属信息）。逐 client 取用 + 异常跳过，等价原
     * {@code failIfOneServerFails(false)} 语义：单个 server 失败不拖累其他。
     */
    private ToolProvider providerOf(List<McpClient> clients) {
        return clients.isEmpty() ? null : new ServerTaggedToolProvider(clients, usageStatsStore);
    }

    /**
     * 逐 server 取工具并包统计层的 ToolProvider。每次 provideTools 现取现包（与热重载语义一致：
     * 客户端被自愈/启停替换后，下一次工具合并即拿到新实例）。统计装饰器在最内层——
     * 外层由 {@code McpFirstToolProvider} 再包 {@code McpToolGuard}/{@code ToolRepetitionGuard}。
     */
    private record ServerTaggedToolProvider(List<McpClient> clients, LlmUsageStatsStore statsStore)
            implements ToolProvider {

        @Override
        public ToolProviderResult provideTools(ToolProviderRequest request) {
            List<AiServiceTool> tools = new ArrayList<>();
            for (McpClient client : clients) {
                try {
                    ToolProviderResult one = McpToolProvider.builder()
                            .mcpClients(List.of(client))
                            .failIfOneServerFails(true)
                            .build()
                            .provideTools(request);
                    if (one == null) {
                        continue;
                    }
                    for (AiServiceTool tool : one.aiServiceTools()) {
                        tools.add(tool.toBuilder()
                                .toolExecutor(new ToolCallStatsExecutor(tool.name(), client.key(),
                                        tool.toolExecutor(), statsStore))
                                .build());
                    }
                } catch (Exception e) {
                    log.warn("MCP server [{}] 工具提供失败（跳过）: {}", client.key(), e.toString());
                }
            }
            return ToolProviderResult.builder().addAll(tools).build();
        }
    }

    private static List<ServerStatus> append(List<ServerStatus> statuses, ServerStatus status) {
        List<ServerStatus> both = new ArrayList<>(statuses);
        both.add(status);
        return List.copyOf(both);
    }

    /** 旧客户端异步关闭：销毁 stdio 子进程/关 http 连接都可能慢，不能占住请求线程。 */
    private static void closeAsyncQuietly(String name, McpClient stale) {
        if (stale == null) {
            return;
        }
        Thread.ofVirtual().name("mcp-close-" + name).start(() -> {
            try {
                stale.close();
            } catch (Exception e) {
                log.warn("MCP server [{}] 旧客户端关闭异常（忽略）: {}", name, McpManager.describe(e));
            }
        });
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

        ToolProvider provider = providerOf(clients);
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
            // 官方 SDK 按 baseUrl.resolve(endpoint) 拼 URL：endpoint 带前导 / 时整个 path 被替换。
            // 因此把完整 url 拆成 origin + path 分别传入，避免 .../{name}/mcp 被截成 /mcp（nginx 405）。
            // url 无 path 时保留默认 /mcp 语义（既有行为不变）。
            URI uri = URI.create(def.url());
            String origin = uri.getScheme() + "://" + uri.getAuthority();
            String path = uri.getPath();
            String endpoint = (path == null || path.isBlank() || "/".equals(path)) ? "/mcp" : path;
            return new OfficialSdkMcpClient(def.name(), origin, endpoint, def.timeout(),
                    def.headers(), def.protocolVersion());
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
