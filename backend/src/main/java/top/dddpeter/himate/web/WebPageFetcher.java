package top.dddpeter.himate.web;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * 网页抓取 HTTP 层：JDK HttpClient + 手动重定向（每一跳过 {@link UrlGuard}）+ 响应体限量。
 *
 * <p>重定向不交给 HttpClient 自动跟随：自动跟随时跳转目标不经过校验，
 * 内网地址可借 302 绕过 SSRF 防护；相对 Location 用 {@link URI#resolve} 归一。
 * 伪装 Chrome UA 以提高普通站点的可达性（agents-flex 同款策略）。
 */
public class WebPageFetcher {

    /** 伪装 UA（agents-flex 同款）：大量站点对无 UA / 非浏览器 UA 返回 403 或空页。 */
    static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    private static final int MAX_REDIRECTS = 5;

    private final HttpClient httpClient;
    private final UrlGuard urlGuard;
    private final Duration requestTimeout;
    private final long maxBodyBytes;

    /** 抓取结果：最终地址（重定向后）、Content-Type、限量后的响应体字节。 */
    record Fetched(URI finalUri, String contentType, byte[] body) {
    }

    public WebPageFetcher(UrlGuard urlGuard, int timeoutSeconds, long maxBodyBytes) {
        this.urlGuard = urlGuard;
        this.requestTimeout = Duration.ofSeconds(Math.max(timeoutSeconds, 1));
        this.maxBodyBytes = maxBodyBytes;
        this.httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)   // 手动跟随：每跳重新校验
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /**
     * 抓取 URL（含逐跳校验的重定向跟随）。
     *
     * @throws IllegalArgumentException URL 不合规（协议/内网地址/解析失败），消息为中文
     * @throws IOException              网络失败、非 2xx、响应超限
     */
    public Fetched fetch(String rawUrl) throws IOException, InterruptedException {
        URI uri = urlGuard.check(rawUrl);
        IOException last = null;
        // 429/5xx 重试一次（指数退避），4xx 不重试（agents-flex 同款分类）
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return fetchOnce(uri);
            } catch (IOException e) {
                last = e;
                if (!retryable(e)) {
                    throw e;
                }
                try {
                    Thread.sleep(300L * (attempt + 1));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw last;
    }

    private Fetched fetchOnce(URI uri) throws IOException, InterruptedException {
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .timeout(requestTimeout)
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                    .GET()
                    .build();
            HttpResponse<InputStream> response =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            if (status >= 300 && status < 400) {
                String location = response.headers().firstValue("Location").orElse(null);
                closeQuietly(response.body());
                if (location == null || location.isBlank()) {
                    throw new IOException("HTTP " + status + " 重定向缺少 Location");
                }
                uri = urlGuard.check(uri.resolve(location).toString());   // 每跳重新校验
                continue;
            }
            if (status < 200 || status >= 300) {
                closeQuietly(response.body());
                throw new IOException("HTTP " + status + (status >= 500 || status == 429 ? " (retryable)" : ""));
            }
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            byte[] body = readLimited(response.body());
            return new Fetched(uri, contentType, body);
        }
        throw new IOException("重定向次数超过 " + MAX_REDIRECTS + " 次");
    }

    /** 429/5xx 才重试（消息带 retryable 标记，避免解析状态码）。 */
    private static boolean retryable(IOException e) {
        return e.getMessage() != null && e.getMessage().contains("retryable");
    }

    /** 限量读取响应体，超限直接失败，防超大响应占满内存。 */
    private byte[] readLimited(InputStream in) throws IOException {
        try (in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            long total = 0;
            int n;
            while ((n = in.read(buffer)) != -1) {
                total += n;
                if (total > maxBodyBytes) {
                    throw new IOException("响应体超过大小上限 " + maxBodyBytes + " 字节");
                }
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static void closeQuietly(InputStream in) {
        try {
            if (in != null) {
                in.close();
            }
        } catch (IOException ignored) {
            // 丢弃重定向响应体
        }
    }
}
