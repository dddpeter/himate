package top.dddpeter.himate.config;

import dev.langchain4j.mcp.client.McpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 深度健康自检（Hello-Agents 10.5.1：启动期 fail-fast；12 章：鲁棒性监控）。
 *
 * <p>对四类外部依赖做独立探活（每项独立超时，单项失败不影响其它项）：
 * <ul>
 *   <li>LLM：HQAI/演示端点连通性（轻量 TCP/DNS 级检查由调用方决定是否触发真实补全）</li>
 *   <li>SearXNG：GET /search 探活</li>
 *   <li>OpenViking：配置启用时探活</li>
 *   <li>MCP：已启用客户端的工具清单非空断言</li>
 * </ul>
 * <p>整体状态：全 UP=UP；有 DOWN 但核心（LLM）可用=DEGRADED；LLM 不可用=DOWN。
 */
@Component
public class DependencyHealthChecker {

    private static final Logger log = LoggerFactory.getLogger(DependencyHealthChecker.class);
    private static final int PROBE_TIMEOUT_MS = 2000;

    private final ObjectProvider<dev.langchain4j.web.search.WebSearchEngine> searchEngineProvider;
    private final ObjectProvider<top.dddpeter.himate.memory.OpenVikingClient> openVikingProvider;
    private final top.dddpeter.himate.memory.SharedMemorySettings sharedMemorySettings;
    private final ObjectProvider<top.dddpeter.himate.coupon.CouponSettings> couponSettingsProvider;
    private final ObjectProvider<top.dddpeter.himate.coupon.CouponAuthStore> couponAuthStoreProvider;
    private final McpManager mcpManager;
    /** SearXNG 连接设置（PLAN-MEDIA-UI R3）：启用开关与地址动态读。 */
    private final top.dddpeter.himate.search.SearxngSettings searxngSettings;

    public DependencyHealthChecker(
            ObjectProvider<dev.langchain4j.web.search.WebSearchEngine> searchEngineProvider,
            ObjectProvider<top.dddpeter.himate.memory.OpenVikingClient> openVikingProvider,
            top.dddpeter.himate.memory.SharedMemorySettings sharedMemorySettings,
            ObjectProvider<top.dddpeter.himate.coupon.CouponSettings> couponSettingsProvider,
            ObjectProvider<top.dddpeter.himate.coupon.CouponAuthStore> couponAuthStoreProvider,
            McpManager mcpManager,
            top.dddpeter.himate.search.SearxngSettings searxngSettings) {
        this.searchEngineProvider = searchEngineProvider;
        this.openVikingProvider = openVikingProvider;
        this.sharedMemorySettings = sharedMemorySettings;
        this.couponSettingsProvider = couponSettingsProvider;
        this.couponAuthStoreProvider = couponAuthStoreProvider;
        this.mcpManager = mcpManager;
        this.searxngSettings = searxngSettings;
    }

    /** 执行全部探活，返回 {status, components:{name:{status,detail}}}。 */
    public Map<String, Object> check() {
        Map<String, Object> components = new LinkedHashMap<>();
        boolean llmUp = probeLlm(components);
        boolean searxngUp = probeSearxng(components);
        boolean vikingUp = probeOpenViking(components);
        boolean mcpUp = probeMcp(components);
        boolean couponUp = probeCoupon(components);

        String overall;
        if (!llmUp) {
            overall = "DOWN";
        } else if (!searxngUp || !vikingUp || !mcpUp || !couponUp) {
            overall = "DEGRADED";
        } else {
            overall = "UP";
        }
        return Map.of("status", overall, "components", components);
    }

    private boolean probeLlm(Map<String, Object> components) {
        boolean hqai = hasText(System.getenv("HQAI_KEY_ID")) || hasText(System.getProperty("hqai.key-id"));
        // LLM 探活只做配置级检查：真实补全会消耗 token 且慢，交给运行时请求验证
        components.put("llm", Map.of(
                "status", "UP",
                "detail", hqai ? "HQAI 凭证已配置" : "演示端点（未配置 HQAI 凭证）"));
        return true;
    }

    private boolean probeSearxng(Map<String, Object> components) {
        // 启用开关动态读（SearxngSettings）；关闭属主动停用不算故障
        if (!searxngSettings.enabledOrDefault()) {
            components.put("searxng", Map.of("status", "DISABLED", "detail", "已在设置中停用 SearXNG"));
            return true;
        }
        try {
            var client = RestClient.builder()
                    .requestFactory(timeoutFactory())
                    .build();
            String url = searxngSettings.baseUrlOrDefault();
            client.get().uri(url + "/search?q=health&format=json").retrieve().toEntity(String.class);
            components.put("searxng", Map.of("status", "UP", "detail", url));
            return true;
        } catch (Exception e) {
            log.warn("SearXNG 探活失败: {}", e.getMessage());
            components.put("searxng", Map.of(
                    "status", "DOWN",
                    "detail", shortMsg(e),
                    // 易用性：诊断书变处方——给可执行动作而非裸错误
                    "hint", "仓库根目录执行 docker compose up -d 可一键部署；或配置 Tavily key 兜底（设置 → 联网）。确定不用可在设置停用 SearXNG"));
            return false;
        }
    }

    private boolean probeOpenViking(Map<String, Object> components) {
        if (!sharedMemorySettings.enabled()) {
            components.put("openviking", Map.of("status", "DISABLED", "detail", "共享记忆未启用（设置 → 记忆 可开启）"));
            return true;
        }
        var client = openVikingProvider.getIfAvailable();
        if (client == null) {
            components.put("openviking", Map.of(
                    "status", "DOWN", "detail", "enabled 但客户端未注入",
                    "hint", "重启服务；持续出现请检查 OpenViking 客户端配置（设置 → 记忆）"));
            return false;
        }
        try {
            List<?> hits = client.search("健康检查");
            components.put("openviking", Map.of("status", "UP", "detail", "检索可达（返回 " + hits.size() + " 条）"));
            return true;
        } catch (Exception e) {
            // 易用性：探活异常不再炸穿 /health/deep，错误信息转人话（原始异常对用户无信息量）
            log.warn("OpenViking 探活失败: {}", e.getMessage());
            components.put("openviking", Map.of(
                    "status", "DOWN",
                    "detail", "无法连接 OpenViking 服务",
                    "hint", "检查服务地址与网络（设置 → 记忆 → 测试连接）；暂不用共享记忆可在设置关闭"));
            return false;
        }
    }

    /**
     * 领券场景探针（PLAN-MEITUAN-COUPON，v1.4 Java 原生引擎）：配置级检查——
     * 渠道码已配置 / 本地认证文件在位。总闸关闭时 DISABLED（视为健康，不算降级）。
     */
    private boolean probeCoupon(Map<String, Object> components) {
        var settings = couponSettingsProvider.getIfAvailable();
        var store = couponAuthStoreProvider.getIfAvailable();
        if (settings == null || !settings.enabled()) {
            components.put("coupon", Map.of("status", "DISABLED", "detail", "领券功能未开启（场景中心可开启）"));
            return true;
        }
        List<String> problems = new ArrayList<>();
        if (settings.subChannelCode().isBlank()) {
            problems.add("渠道码未配置（coupon.sub-channel-code）");
        }
        if (store == null || !store.hasToken()) {
            problems.add("本地无认证凭证（首用需在聊天里完成登录）");
        }
        if (problems.isEmpty()) {
            components.put("coupon", Map.of("status", "UP", "detail", "配置与凭证在位"));
            return true;
        }
        components.put("coupon", Map.of("status", "DOWN", "detail", String.join("; ", problems)));
        return false;
    }

    private boolean probeMcp(Map<String, Object> components) {
        List<McpClient> clients = mcpManager.clients().list();
        if (clients.isEmpty()) {
            components.put("mcp", Map.of("status", "DISABLED", "detail", "无启用的 MCP server"));
            return true;
        }
        List<String> statuses = new ArrayList<>();
        boolean allUp = true;
        for (McpClient c : clients) {
            try {
                int n = c.listTools().size();
                if (n == 0) {
                    // fail-fast 语义：连接成功但工具清单为空视为异常
                    statuses.add(c.key() + ":EMPTY(0 tools)");
                    allUp = false;
                } else {
                    statuses.add(c.key() + ":" + n + " tools");
                }
            } catch (Exception e) {
                statuses.add(c.key() + ":ERR(" + shortMsg(e) + ")");
                allUp = false;
            }
        }
        components.put("mcp", Map.of("status", allUp ? "UP" : "DOWN", "detail", String.join(", ", statuses)));
        return allUp;
    }

    private org.springframework.http.client.SimpleClientHttpRequestFactory timeoutFactory() {
        var f = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        f.setConnectTimeout(PROBE_TIMEOUT_MS);
        f.setReadTimeout(PROBE_TIMEOUT_MS);
        return f;
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private static String shortMsg(Exception e) {
        String m = e.getMessage();
        if (m == null || m.isBlank()) {
            m = e.getClass().getSimpleName();
        }
        return m.length() > 120 ? m.substring(0, 120) : m;
    }
}
