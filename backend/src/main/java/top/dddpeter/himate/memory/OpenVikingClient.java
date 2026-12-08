package top.dddpeter.himate.memory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * OpenViking 共享记忆客户端（HTTP）。
 *
 * <p>配置来源：{@link SharedMemorySettings}（SQLite 落库 + env 默认）。每次调用取当前快照，
 * 因此管理界面改完配置立即生效，无需重启；RestClient 按 baseUrl+apiKey 缓存，配置不变不重建。
 *
 * <p>仅封装三条契约：
 * <ul>
 *   <li>语义检索 {@code POST /api/v1/search/search} → {@code result.memories[]}</li>
 *   <li>记忆写入 {@code POST /api/v1/sessions/{sid}/messages}（auto-commit 自动提取长期记忆）</li>
 *   <li>记忆删除 {@code DELETE /api/v1/memories?uri=}（契约尚未实测，失败降级只读）</li>
 * </ul>
 *
 * <p>错误策略：任何失败都不抛出——search 返回空列表、save 返回 false、delete 返回 ok=false，
 * 由调用方降级。唯一例外是 {@link #test(Cfg)}：连通性验证需要把失败原因返回给管理界面。
 */
@Component
public class OpenVikingClient {

    private static final Logger log = LoggerFactory.getLogger(OpenVikingClient.class);

    /** 动态配置模式（Spring 注入）；两者互斥。 */
    private final SharedMemorySettings settings;
    /** 固定配置模式（测试/直连用）。 */
    private final SharedMemorySettings.Cfg fixedCfg;

    private volatile RestClient cachedClient;
    private volatile String cachedKey;

    @Autowired
    public OpenVikingClient(SharedMemorySettings settings) {
        this.settings = settings;
        this.fixedCfg = null;
    }

    /** 固定配置构造（单测与脚本直连使用；视为已启用）。 */
    public OpenVikingClient(String baseUrl, String apiKey, String sessionPrefix, int searchLimit) {
        this.settings = null;
        this.fixedCfg = new SharedMemorySettings.Cfg(true, baseUrl, apiKey, sessionPrefix, searchLimit).normalized();
    }

    /** 单条共享记忆命中。 */
    public record MemoryHit(String uri, double score, String abstractText) {}

    /** 删除结果：ok=false 时携带可读错误（调用方降级，不抛异常）。 */
    public record DeleteResult(boolean ok, String error) {}

    /** 连通性验证结果（管理界面「测试连接」用）。 */
    public record TestResult(boolean ok, int hits, String error) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class SearchResponse {
        public SearchResult result;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class SearchResult {
        public List<MemoryItem> memories;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class MemoryItem {
        public String uri;
        public double score;
        public String abstractText;

        @com.fasterxml.jackson.annotation.JsonProperty("abstract")
        public void setAbstractText(String v) {
            this.abstractText = v;
        }
    }

    /** 当前生效配置。 */
    public SharedMemorySettings.Cfg cfg() {
        return fixedCfg != null ? fixedCfg : settings.current();
    }

    /** 共享记忆是否启用（运行时判断，配置变更即时生效）。 */
    public boolean isEnabled() {
        return cfg().enabled();
    }

    /** 语义检索共享记忆（默认条数）；失败返回空列表（不抛异常）。 */
    public List<MemoryHit> search(String query) {
        return search(query, cfg().searchLimit());
    }

    /** 语义检索共享记忆（指定条数，1~20 钳制）；失败返回空列表（不抛异常）。 */
    public List<MemoryHit> search(String query, int limit) {
        int capped = Math.max(1, Math.min(SharedMemorySettings.MAX_SEARCH_LIMIT, limit));
        SharedMemorySettings.Cfg c = cfg();
        try {
            SearchResponse resp = clientFor(c).post()
                    .uri("/api/v1/search/search")
                    .body(Map.of("query", query, "limit", capped))
                    .retrieve()
                    .body(SearchResponse.class);
            if (resp == null || resp.result == null || resp.result.memories == null) {
                return List.of();
            }
            return resp.result.memories.stream()
                    .map(m -> new MemoryHit(m.uri, m.score, m.abstractText))
                    .toList();
        } catch (Exception e) {
            log.warn("OpenViking 检索失败（已降级为空结果）: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 按 uri 删除一条共享记忆。契约尚未实测（PLAN-V3 R2）：失败降级只读，
     * 返回 ok=false + 可读错误，由管理界面提示。
     */
    public DeleteResult deleteMemory(String uri) {
        try {
            clientFor(cfg()).delete()
                    .uri("/api/v1/memories?uri={uri}", uri)
                    .retrieve()
                    .toBodilessEntity();
            return new DeleteResult(true, null);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("OpenViking 删除失败: uri={} error={}", uri, msg);
            return new DeleteResult(false, msg);
        }
    }

    /** 写入一条共享记忆（auto-commit 自动提取）；失败返回 false（不抛异常）。 */
    public boolean save(String role, String content) {
        SharedMemorySettings.Cfg c = cfg();
        String sessionId = c.sessionPrefix() + "-" + LocalDate.now();
        try {
            clientFor(c).post()
                    .uri("/api/v1/sessions/{sid}/messages", sessionId)
                    .body(Map.of("role", role, "content", content))
                    .retrieve()
                    .body(String.class);
            return true;
        } catch (Exception e) {
            log.warn("OpenViking 写入失败: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 连通性验证：用给定配置（不落库、不影响生效配置）做一次最小检索。
     * 返回 ok=false 时 error 为可读原因（鉴权失败/无法连接/HTTP 状态等）。
     * 仅由管理界面的「测试连接」调用；保存流程不依赖它。
     */
    public TestResult test(SharedMemorySettings.Cfg candidate) {
        SharedMemorySettings.Cfg c = candidate.normalized();
        if (c.baseUrl() == null || c.baseUrl().isBlank()) {
            return new TestResult(false, 0, "服务地址不能为空");
        }
        try {
            SearchResponse resp = buildClient(c).post()
                    .uri("/api/v1/search/search")
                    .body(Map.of("query", "连接测试", "limit", 1))
                    .retrieve()
                    .body(SearchResponse.class);
            int hits = (resp == null || resp.result == null || resp.result.memories == null)
                    ? 0 : resp.result.memories.size();
            return new TestResult(true, hits, null);
        } catch (Exception e) {
            return new TestResult(false, 0, readableError(e));
        }
    }

    /** 把 HTTP 异常翻译成管理界面能看懂的提示。 */
    private static String readableError(Exception e) {
        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (msg.contains("401") || msg.contains("403")) {
            return "鉴权失败（API Key 不正确或无权限）";
        }
        if (msg.contains("404")) {
            return "服务地址可达，但接口路径不存在（请确认是 OpenViking 服务）";
        }
        // 连接类错误看 cause 链（评审）：外层是 ResourceAccessException，其 message 随系统
        // Locale 本地化（中文环境是「连接被拒绝」），按 message 匹配英文会漏判落到原文分支
        if (hasCause(e, java.net.ConnectException.class)
                || msg.contains("Connection refused") || msg.contains("connect timed out")
                || msg.contains("UnknownHost")) {
            return "无法连接服务（检查地址/端口/网络）";
        }
        if (msg.contains("timed out") || msg.contains("Read timed out")) {
            return "连接超时（服务无响应）";
        }
        return msg;
    }

    /** cause 链（防自引用环）里是否存在目标类型。 */
    private static boolean hasCause(Throwable e, Class<? extends Throwable> type) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /** 复用缓存客户端：仅当 baseUrl 或 apiKey 变化时重建。 */
    private RestClient clientFor(SharedMemorySettings.Cfg c) {
        String key = c.baseUrl() + "|" + c.apiKey();
        RestClient client = cachedClient;
        if (client == null || !key.equals(cachedKey)) {
            synchronized (this) {
                if (cachedClient == null || !key.equals(cachedKey)) {
                    cachedClient = buildClient(c);
                    cachedKey = key;
                    log.info("OpenVikingClient 客户端重建: baseUrl={} auth={}",
                            c.baseUrl(), c.apiKey().isEmpty() ? "none" : "api-key");
                }
                client = cachedClient;
            }
        }
        return client;
    }

    private static RestClient buildClient(SharedMemorySettings.Cfg c) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) Duration.ofSeconds(5).toMillis());
        factory.setReadTimeout((int) Duration.ofSeconds(10).toMillis());
        RestClient.Builder builder = RestClient.builder()
                .baseUrl(c.baseUrl())
                .requestFactory(factory);
        if (!c.apiKey().isEmpty()) {
            builder.defaultHeader("X-API-Key", c.apiKey());
        }
        return builder.build();
    }
}
