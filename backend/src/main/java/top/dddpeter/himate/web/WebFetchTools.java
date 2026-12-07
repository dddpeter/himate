package top.dddpeter.himate.web;

import com.vladsch.flexmark.html2md.converter.FlexmarkHtmlConverter;
import com.vladsch.flexmark.util.data.MutableDataSet;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import top.dddpeter.himate.tools.StopCheck;

/**
 * 网页抓取工具（PLAN-WEB-TOOLS，移植自 agents-flex WebFetchTool，JDK HttpClient 重写）。
 *
 * <p>两级策略：HTTP 直抓（清洗 script/style → flexmark 转 Markdown）；
 * 正文不足 200 字符（JS 渲染/反爬）或非文本类型（PDF 等）时，经
 * {@code r.jina.ai} Reader 服务降级转换（开关可关，关闭后绝不向第三方发送 URL）。
 *
 * <p>治理内建（照 SearXNGSearchEngine/GuardedSearchTool 模式，不依赖模型自律）：
 * 每次请求含重定向每一跳过 {@link UrlGuard}（SSRF 防护，agents-flex 缺失项）；
 * 会话级抓取硬预算（{@code @ToolMemoryId} 计数，防循环抓取）；
 * URL → 内容缓存（15 分钟 TTL，重复抓取不出网）；返回内容统一截断控制 Observation 体积。
 *
 * <p>工具始终注册（CHAT/RESEARCH），总闸在每次调用时读当前值
 * （{@link WebFetchSettings}，SQLite），管理界面开关即时生效。
 */
@Component
public class WebFetchTools {

    private static final Logger log = LoggerFactory.getLogger(WebFetchTools.class);

    /** 直抓正文低于该字符数时尝试 Jina Reader 降级（agents-flex 同款阈值）。 */
    private static final int MIN_USEFUL_CHARS = 200;

    private static final long CACHE_TTL_MS = 15 * 60 * 1000L;
    private static final int CACHE_MAX = 128;

    private static final Pattern[] NOISE_BLOCKS = {
            Pattern.compile("(?s)<script[^>]*>.*?</script>", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(?s)<style[^>]*>.*?</style>", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(?s)<noscript[^>]*>.*?</noscript>", Pattern.CASE_INSENSITIVE),
            // 页面被截断时的未闭合 script/style（清不掉会整段进正文）
            Pattern.compile("(?s)<script[^>]*>.*$", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(?s)<style[^>]*>.*$", Pattern.CASE_INSENSITIVE),
    };

    private static final FlexmarkHtmlConverter HTML_TO_MD =
            FlexmarkHtmlConverter.builder(new MutableDataSet()).build();

    private final WebFetchSettings settings;
    private final WebFetchProperties properties;
    private final WebPageFetcher fetcher;

    private record CachedPage(String content, long at) {
    }

    private final Map<String, CachedPage> cache = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> fetchCounters = new ConcurrentHashMap<>();

    /**
     * Spring 装配构造：本类存在第二个（包私有测试）构造器，多构造器时必须用
     * {@code @Autowired} 显式指定，否则 Spring 回退找默认构造器导致启动失败。
     */
    @Autowired
    public WebFetchTools(WebFetchSettings settings, WebFetchProperties properties) {
        this(settings, properties, new UrlGuard());
    }

    /** 测试构造：可注入放行回环的 {@link UrlGuard}，用本地 HttpServer 走全链路。 */
    WebFetchTools(WebFetchSettings settings, WebFetchProperties properties, UrlGuard urlGuard) {
        this.settings = settings;
        this.properties = properties;
        this.fetcher = new WebPageFetcher(urlGuard, properties.getTimeoutSeconds(),
                properties.getMaxBodyBytes());
    }

    @Tool(name = "web_fetch", value = "网页抓取：给定 http/https 网址，抓取页面正文并转成 Markdown 返回。"
            + "适合在联网搜索拿到链接后深入阅读页面内容；每次只抓取一个网址，超长正文会被截断。")
    public String webFetch(@P(value = "要抓取的网页 URL，必须以 http:// 或 https:// 开头", name = "url") String url,
            @ToolMemoryId Object memoryId) {
        // 停止检查（真停止）：抓取是秒级到几十秒的长任务，入口拦一次
        StopCheck.throwIfStopped(memoryId);
        if (!settings.enabled()) {
            return "【系统提示】网页抓取功能未开启（可在 设置 → 联网 中开启）。";
        }
        if (!acquireBudget(memoryId)) {
            return "【系统提示】网页抓取次数已达上限（" + properties.getMaxFetches()
                    + " 次），不能再调用抓取工具，请基于已获取的内容整理输出。";
        }
        try {
            return cachedOrFetch(url);
        } catch (IllegalArgumentException e) {
            // UrlGuard 拦截：消息本身是给模型看的中文原因
            return "【网页抓取失败】" + e.getMessage();
        } catch (Exception e) {
            log.warn("web_fetch 失败: {} error={}", redactUrl(url), rootMessage(e));
            return "【网页抓取失败】" + rootMessage(e);
        }
    }

    // ==================== 主流程 ====================

    private String cachedOrFetch(String url) throws Exception {
        String target = url == null ? "" : url.trim();
        String key = normalizeKey(target);
        CachedPage hit = cache.get(key);
        if (hit != null && System.currentTimeMillis() - hit.at() < CACHE_TTL_MS) {
            log.debug("web_fetch 缓存命中: {}", redactUrl(key));
            return hit.content();
        }
        String content = fetchAndProcess(target);
        // 容量治理：超上限先清过期条目，仍超则整体清空（防长期运行内存泄漏）
        if (cache.size() >= CACHE_MAX) {
            long now = System.currentTimeMillis();
            cache.entrySet().removeIf(e -> now - e.getValue().at() > CACHE_TTL_MS);
            if (cache.size() >= CACHE_MAX) {
                cache.clear();
            }
        }
        cache.put(key, new CachedPage(content, System.currentTimeMillis()));
        return content;
    }

    /** 缓存键归一化：trim + query 参数排序，使 {@code ?a=1&b=2} 与 {@code ?b=2&a=1} 命中同一条。 */
    private static String normalizeKey(String url) {
        if (url == null) {
            return "";
        }
        String u = url.trim();
        int q = u.indexOf('?');
        if (q < 0) {
            return u;
        }
        int hash = u.indexOf('#', q);
        String base = u.substring(0, q);
        String query = hash < 0 ? u.substring(q + 1) : u.substring(q + 1, hash);
        if (query.isEmpty()) {
            return base;
        }
        String[] parts = query.split("&");
        java.util.Arrays.sort(parts);
        return base + "?" + String.join("&", parts);
    }

    /**
     * 两级抓取：直抓（清洗→转 Markdown）→ 正文不足或类型不支持时 Jina 降级；
     * 两条路都拿不到有效内容则抛原始错误。
     */
    private String fetchAndProcess(String url) throws Exception {
        if (url.isBlank()) {
            throw new IllegalArgumentException("URL 不能为空");
        }
        Exception directError = null;
        String direct = null;
        String finalUrl = url;
        try {
            WebPageFetcher.Fetched fetched = fetcher.fetch(url);
            finalUrl = fetched.finalUri().toString();
            direct = renderBody(fetched);
        } catch (IllegalArgumentException e) {
            throw e;   // SSRF/协议拦截：终止，不降级 Jina（降级会把被拦 URL 发给第三方）
        } catch (Exception e) {
            directError = e;
        }
        if (direct != null && direct.length() >= MIN_USEFUL_CHARS) {
            return withSource(finalUrl, direct, false);
        }
        if (settings.jinaEnabled()) {
            try {
                String markdown = fetchViaJina(url);
                if (markdown != null && !markdown.isBlank()) {
                    return withSource(url, markdown, true);
                }
            } catch (Exception e) {
                log.info("Jina Reader 降级失败: {}", rootMessage(e));
            }
        }
        if (direct != null && !direct.isBlank()) {
            return withSource(finalUrl, direct, false);   // 短内容也返回，比没有强
        }
        if (directError != null) {
            throw directError;
        }
        throw new IOException("页面无有效正文");
    }

    /** 按 Content-Type 把响应体渲染成文本：HTML 清洗转 Markdown，文本/JSON 原样，二进制返回 null（交给 Jina）。 */
    private String renderBody(WebPageFetcher.Fetched fetched) {
        String contentType = fetched.contentType() == null ? "" : fetched.contentType();
        String lower = contentType.toLowerCase(Locale.ROOT);
        if (lower.contains("html")) {
            String html = CharsetDetector.decode(contentType, fetched.body());
            return htmlToMarkdown(cleanHtml(html)).trim();
        }
        if (lower.contains("json") || lower.contains("xml") || lower.startsWith("text/")) {
            return CharsetDetector.decode(contentType, fetched.body()).trim();
        }
        return null;
    }

    /** Jina Reader：GET {jinaBaseUrl}/{url}，返回服务端转好的 Markdown。 */
    private String fetchViaJina(String url) throws Exception {
        WebPageFetcher.Fetched fetched =
                fetcher.fetch(properties.getJinaBaseUrl() + "/" + url);
        return CharsetDetector.decode(fetched.contentType(), fetched.body()).trim();
    }

    // ==================== 内容处理 ====================

    private static String cleanHtml(String html) {
        String cleaned = html;
        for (Pattern pattern : NOISE_BLOCKS) {
            cleaned = pattern.matcher(cleaned).replaceAll("");
        }
        return cleaned;
    }

    private static String htmlToMarkdown(String html) {
        try {
            return HTML_TO_MD.convert(html);
        } catch (Exception e) {
            log.warn("flexmark 转换失败，退回原始 HTML: {}", e.getMessage());
            return html;
        }
    }

    private String withSource(String url, String content, boolean viaJina) {
        String header = "来源: " + url + (viaJina ? "（经 Jina Reader 转换）" : "");
        return truncate(header + "\n\n" + content);
    }

    /** 截断到 maxContentLength，控制 Observation token 体积。 */
    private String truncate(String content) {
        int max = properties.getMaxContentLength();
        return content.length() <= max ? content
                : content.substring(0, max) + "\n…（内容过长已截断）";
    }

    // ==================== 预算与缓存 ====================

    /** 会话级抓取预算：@ToolMemoryId 注入会话 ID（照 GuardedSearchTool 计数模式）。 */
    private boolean acquireBudget(Object memoryId) {
        if (memoryId == null) {
            return true;
        }
        int used = fetchCounters.computeIfAbsent(memoryId.toString(), k -> new AtomicInteger())
                .incrementAndGet();
        return used <= properties.getMaxFetches();
    }

    /** 会话结束后清理计数与缓存（AssistantRegistry.clearSession 调用）。 */
    public void clearSession(String sessionId) {
        fetchCounters.remove(sessionId);
    }

    /** 某会话已用抓取次数（预算进度展示用；未调用过返回 0）。 */
    public int used(String sessionId) {
        if (sessionId == null) {
            return 0;
        }
        AtomicInteger counter = fetchCounters.get(sessionId);
        return counter == null ? 0 : counter.get();
    }

    /** 抓取预算上限（progress 事件展示用）。 */
    public int maxFetches() {
        return properties.getMaxFetches();
    }

    /** 日志用：query 里的值全部抹掉（token/code/签名这类凭证常挂在 URL 上，日志会被贴出去）。 */
    static String redactUrl(String url) {
        if (url == null) {
            return "";
        }
        int q = url.indexOf('?');
        if (q < 0) {
            return url;
        }
        int hash = url.indexOf('#', q);
        String query = hash < 0 ? url.substring(q + 1) : url.substring(q + 1, hash);
        StringBuilder sb = new StringBuilder(url.substring(0, q)).append('?');
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (!pair.isEmpty()) {
                sb.append(eq < 0 ? pair : pair.substring(0, eq + 1) + "<redacted>").append('&');
            }
        }
        if (sb.charAt(sb.length() - 1) == '&') {
            sb.setLength(sb.length() - 1);
        }
        return hash < 0 ? sb.toString() : sb.append(url, hash, url.length()).toString();
    }

    private static String rootMessage(Exception e) {
        String message = e.getMessage();
        return message == null || message.isBlank() ? e.getClass().getSimpleName() : message;
    }
}
