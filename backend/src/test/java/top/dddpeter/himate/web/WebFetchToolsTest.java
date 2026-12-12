package top.dddpeter.himate.web;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import top.dddpeter.himate.db.SessionMetaStore;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WebFetchTools 全链路单测：本地 {@link HttpServer}（127.0.0.1）+
 * 放行回环的 {@link UrlGuard}，不出网。
 *
 * <p>覆盖：HTML→Markdown 与噪音清洗、GBK 乱码解码、重定向逐跳校验
 * （跳私网被拦）、Jina Reader 降级（本地模拟）、缓存、错误文案、
 * 总闸、会话抓取预算、内容截断。
 */
class WebFetchToolsTest {

    private HttpServer server;
    private int port;
    private final AtomicInteger pageHits = new AtomicInteger();
    private final AtomicInteger shortHits = new AtomicInteger();
    private final AtomicInteger jinaHits = new AtomicInteger();

    private static final String HTML_PAGE = """
            <html><head><title>测试页面</title>
            <script>alert('should-be-removed')</script>
            <style>.a { color: red }</style></head>
            <body><h1>主标题</h1><p>这是<b>加粗</b>的正文段落，用于验证转换。</p>
            <p>这是一段足够长的正文内容，用来保证直抓结果超过降级阈值（两百个字符），"""
            + "从而验证 HTTP 直抓与 HTML 转 Markdown 的完整链路。".repeat(6)
            + """
            </p>
            <a href="https://example.com/next">下一页链接</a></body></html>""";

    @BeforeEach
    void startServer() throws Exception {
        pageHits.set(0);
        shortHits.set(0);
        jinaHits.set(0);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

        server.createContext("/page", ex -> {
            pageHits.incrementAndGet();
            respond(ex, 200, "text/html; charset=utf-8",
                    HTML_PAGE.getBytes(StandardCharsets.UTF_8));
        });

        // 正文 < 200 字符：触发 Jina 降级
        server.createContext("/short", ex -> {
            shortHits.incrementAndGet();
            respond(ex, 200, "text/html; charset=utf-8",
                    "<html><body><p>太短的页面</p></body></html>".getBytes(StandardCharsets.UTF_8));
        });

        // GBK 编码且不声明 charset：验证乱码探测路径
        server.createContext("/gbk", ex -> {
            String paragraph = "这是一段用于验证GBK编码解码的中文正文，包含常见汉字与标点符号。";
            String html = "<html><head><title>GBK页面</title></head><body>"
                    + paragraph.repeat(10) + "</body></html>";
            respond(ex, 200, "text/html", html.getBytes("GBK"));
        });

        // 302 → 相对路径 /page（正常重定向，应跟随并给出最终来源）
        server.createContext("/redir", ex -> {
            ex.getResponseHeaders().add("Location", "/page");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });

        // 302 → 私网地址：重定向逐跳校验必须拦截
        server.createContext("/evil-redir", ex -> {
            ex.getResponseHeaders().add("Location", "http://192.168.1.1/admin");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });

        server.createContext("/missing", ex -> {
            ex.sendResponseHeaders(404, -1);
            ex.close();
        });

        server.createContext("/data.json", ex ->
                respond(ex, 200, "application/json",
                        ("{\"ok\":true,\"msg\":\"原始JSON正文\","
                                + "\"items\":[1,2,3,4,5],\"desc\":\"一段足够长的JSON内容\"}").repeat(6)
                                .getBytes(StandardCharsets.UTF_8)));

        // 根路径兜底：本地模拟 Jina Reader（返回转好的 Markdown）
        server.createContext("/", ex -> {
            jinaHits.incrementAndGet();
            String md = "# Jina转换的标题\n\n这是由 Jina Reader 返回的 Markdown 正文，"
                    + "用来验证降级链路确实被走到了。".repeat(5);
            respond(ex, 200, "text/plain; charset=utf-8",
                    md.getBytes(StandardCharsets.UTF_8));
        });

        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int status,
            String contentType, byte[] body) throws java.io.IOException {
        ex.getResponseHeaders().add("Content-Type", contentType);
        ex.sendResponseHeaders(status, body.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(body);
        }
    }

    // ==================== 构造 ====================

    private SessionMetaStore memoryStore() {
        return new SessionMetaStore(null) {
            private final java.util.Map<String, String> kv = new java.util.HashMap<>();

            @Override
            public String getConfig(String key) {
                return kv.get(key);
            }

            @Override
            public void putConfig(String key, String value) {
                kv.put(key, value);
            }
        };
    }

    private WebFetchProperties props() {
        WebFetchProperties p = new WebFetchProperties();
        p.setJinaBaseUrl("http://127.0.0.1:" + port);   // Jina 降级指向本地模拟服务
        return p;
    }

    private WebFetchTools tools() {
        WebFetchProperties p = props();
        return tools(p, new WebFetchSettings(memoryStore(), p));
    }

    private WebFetchTools tools(WebFetchProperties p, WebFetchSettings s) {
        return new WebFetchTools(s, p, new UrlGuard(true));
    }

    private String url(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    // ==================== 用例 ====================

    @Test
    void html转markdown并清洗噪音() {
        WebFetchTools tools = tools();
        String result = tools.webFetch(url("/page"), "s-html");
        assertTrue(result.contains("来源: " + url("/page")));
        assertTrue(result.contains("主标题"));
        assertTrue(result.contains("加粗"));
        assertTrue(result.contains("下一页链接"));
        assertFalse(result.contains("alert"), "script 内容应被清洗");
        assertFalse(result.contains("color: red"), "style 内容应被清洗");
    }

    @Test
    void gbk页面正确解码() {
        String result = tools().webFetch(url("/gbk"), "s-gbk");
        assertTrue(result.contains("用于验证GBK编码解码的中文正文"));
        assertFalse(result.contains("\uFFFD"), "不应残留替换符");
    }

    @Test
    void 正常重定向跟随且来源为最终地址() {
        String result = tools().webFetch(url("/redir"), "s-redir");
        assertTrue(result.contains("来源: " + url("/page")));
        assertEquals(1, pageHits.get());
    }

    @Test
    void 重定向到私网地址被拦截() {
        String result = tools().webFetch(url("/evil-redir"), "s-evil");
        assertTrue(result.startsWith("【网页抓取失败】"));
        assertTrue(result.contains("内网"), "应说明内网拦截原因");
    }

    @Test
    void 短正文触发jina降级() {
        WebFetchTools tools = tools();
        String result = tools.webFetch(url("/short"), "s-jina");
        assertTrue(result.contains("经 Jina Reader 转换"));
        assertTrue(result.contains("Jina Reader 返回的 Markdown 正文"));
        assertEquals(1, shortHits.get());
        assertEquals(1, jinaHits.get());
    }

    @Test
    void jina关闭时短正文直接返回不降级() {
        WebFetchProperties p = props();
        WebFetchSettings settings = new WebFetchSettings(memoryStore(), p);
        settings.setJinaEnabled(false);
        String result = tools(p, settings).webFetch(url("/short"), "s-nojina");
        assertTrue(result.contains("太短的页面"));
        assertEquals(0, jinaHits.get(), "Jina 关闭时绝不发起降级请求");
    }

    @Test
    void 二进制类型经jina转换() {
        // octet-stream 非 text：直抓放弃 → Jina 降级
        server.createContext("/file.bin", ex ->
                respond(ex, 200, "application/octet-stream", new byte[]{1, 2, 3}));
        String result = tools().webFetch(url("/file.bin"), "s-bin");
        assertTrue(result.contains("经 Jina Reader 转换"));
    }

    @Test
    void json内容原样返回() {
        String result = tools().webFetch(url("/data.json"), "s-json");
        assertTrue(result.contains("\"ok\":true"));
    }

    @Test
    void 页面不存在返回中文错误文案() {
        // 关闭 Jina 降级：本地模拟的 Jina 会把 404 也"救活"，该用例专注直抓错误文案
        WebFetchProperties p = props();
        WebFetchSettings settings = new WebFetchSettings(memoryStore(), p);
        settings.setJinaEnabled(false);
        String result = tools(p, settings).webFetch(url("/missing"), "s-404");
        assertTrue(result.startsWith("【网页抓取失败】"));
        assertTrue(result.contains("HTTP 404"));
    }

    @Test
    void 相同url命中缓存只出网一次() {
        WebFetchTools tools = tools();
        String first = tools.webFetch(url("/page"), "s-cache");
        String second = tools.webFetch(url("/page"), "s-cache");
        assertEquals(first, second);
        assertEquals(1, pageHits.get(), "第二次应命中缓存，不重复出网");
    }

    @Test
    void 会话抓取预算超限() {
        WebFetchProperties p = props();
        p.setMaxFetches(1);
        WebFetchTools tools = tools(p, new WebFetchSettings(memoryStore(), p));

        String first = tools.webFetch(url("/page"), "s-budget");
        assertTrue(first.contains("主标题"));
        String second = tools.webFetch(url("/short"), "s-budget");
        assertTrue(second.contains("抓取次数已达上限"), "第二次应被预算拦截");
        assertEquals(1, pageHits.get(), "预算拦截后不应出网");
        assertEquals(0, shortHits.get());
    }

    @Test
    void 总闸关闭时直接拒绝() {
        WebFetchProperties p = props();
        WebFetchSettings settings = new WebFetchSettings(memoryStore(), p);
        settings.setEnabled(false);
        String result = tools(p, settings).webFetch(url("/page"), "s-off");
        assertTrue(result.contains("网页抓取功能未开启"));
        assertEquals(0, pageHits.get());
    }

    @Test
    void 超长内容完整返回不截断() {
        // 不再按 chars 估算截断——半截网页内容进 tool result 是错误封装（同 DocumentTools 截断删除口径）
        WebFetchProperties p = props();
        p.setMaxContentLength(300);  // 配置保留但不再驱动截断
        String result = tools(p, new WebFetchSettings(memoryStore(), p))
                .webFetch(url("/gbk"), "s-full");
        assertTrue(result.contains("GBK"), "应完整返回原文而非截断");
        assertFalse(result.contains("已截断"), "不再出现截断提示");
    }

    @Test
    void 非法url被urlguard拦截() {
        String result = tools().webFetch("ftp://example.com/x", "s-scheme");
        assertTrue(result.contains("仅支持 http/https"));
        String internal = tools().webFetch("http://10.0.0.5:8080/", "s-internal");
        assertTrue(internal.contains("内网"));
    }

    @Test
    void 日志里的URL抹掉查询参数的值() {
        assertEquals("https://a.b/c?token=<redacted>&code=<redacted>",
                WebFetchTools.redactUrl("https://a.b/c?token=abc&code=x y"));
        assertEquals("https://a.b/c?flag", WebFetchTools.redactUrl("https://a.b/c?flag"));
        assertEquals("https://a.b/c", WebFetchTools.redactUrl("https://a.b/c"));
        assertEquals("https://a.b/p?x=<redacted>#frag", WebFetchTools.redactUrl("https://a.b/p?x=1#frag"));
        assertEquals("", WebFetchTools.redactUrl(null));
    }
}
