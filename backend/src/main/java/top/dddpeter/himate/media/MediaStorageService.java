package top.dddpeter.himate.media;

import top.dddpeter.himate.tools.FileStorageService;
import top.dddpeter.himate.web.UrlGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

/**
 * 媒体资源本地化服务。
 *
 * <p>将 provider 返回的远端资源（常为临时签名 URL）下载到本地存储目录，
 * 返回相对文件名，使资源可持久访问。失败时返回 null，调用方降级使用原 URL。
 *
 * <p>复用 {@link FileStorageService} 的存储根目录（{@code storage.local-path}），
 * 不重复实现磁盘逻辑；仅补充「下载远端 URL」这一能力。
 *
 * <p>安全与资源上限：
 * <ul>
 *   <li>下载前用 {@link UrlGuard} 校验 URL（拒内网/回环/保留地址，防 SSRF 侧信道探测）；</li>
 *   <li>限制单文件大小（Content-Length 与累计读取双保险），避免超大响应写满磁盘；</li>
 *   <li>拒绝 {@code text/html} 响应（多为错误页），下载失败清理半截文件。</li>
 * </ul>
 */
@Component
public class MediaStorageService {

    private static final Logger log = LoggerFactory.getLogger(MediaStorageService.class);

    /** 单个本地化资源的最大字节数（32MB，覆盖常见图片/音频）。 */
    static final long MAX_DOWNLOAD_BYTES = 32L * 1024 * 1024;
    private static final int BUFFER_SIZE = 8192;

    private final FileStorageService fileStorageService;
    private final UrlGuard urlGuard;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    @org.springframework.beans.factory.annotation.Autowired
    public MediaStorageService(FileStorageService fileStorageService) {
        this(fileStorageService, new UrlGuard());
    }

    /** 测试构造：可注入放行回环的 {@link UrlGuard}，用本地 HttpServer 走全链路。 */
    MediaStorageService(FileStorageService fileStorageService, UrlGuard urlGuard) {
        this.fileStorageService = fileStorageService;
        this.urlGuard = urlGuard;
    }

    /**
     * 下载远端资源到本地。
     *
     * @param remoteUrl 远端资源 URL
     * @param extension 文件扩展名（如 {@code "png"} / {@code "mp3"}），无点号
     * @return 本地相对文件名；失败返回 null
     */
    public String downloadToLocal(String remoteUrl, String extension) {
        if (remoteUrl == null || remoteUrl.isBlank()) {
            return null;
        }
        URI uri;
        try {
            uri = urlGuard.check(remoteUrl);
        } catch (IllegalArgumentException e) {
            log.warn("媒体下载已拦截不合法 URL: {}", e.getMessage());
            return null;
        }
        String ext = (extension == null || extension.isBlank()) ? "bin" : extension.replace(".", "");
        String filename = UUID.randomUUID() + "." + ext;
        Path target = fileStorageService.resolve(filename);

        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(Duration.ofSeconds(60))
                    .GET()
                    .build();
            HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                log.warn("下载媒体失败 HTTP {}: {}", resp.statusCode(), redact(remoteUrl));
                return null;
            }
            String contentType = resp.headers().firstValue("Content-Type").orElse("");
            if (contentType.toLowerCase().startsWith("text/html")) {
                log.warn("下载媒体失败：响应为 HTML（疑似错误页）: {}", redact(remoteUrl));
                return null;
            }
            long declared = resp.headers().firstValueAsLong("Content-Length").orElse(-1L);
            if (declared > MAX_DOWNLOAD_BYTES) {
                log.warn("下载媒体失败：声明大小 {} 超过上限 {}: {}", declared, MAX_DOWNLOAD_BYTES, redact(remoteUrl));
                return null;
            }
            try (InputStream in = resp.body()) {
                copyLimited(in, target);
            }
            log.info("媒体已本地化: {} → {}", redact(remoteUrl), filename);
            return filename;
        } catch (Exception e) {
            log.warn("下载媒体异常，降级使用远端 URL {}: {}", redact(remoteUrl), e.getMessage());
            try {
                Files.deleteIfExists(target);
            } catch (IOException ignored) {
            }
            return null;
        }
    }

    /** 边读边写并累计校验上限：超限即抛异常（调用方清理半截文件）。 */
    private static void copyLimited(InputStream in, Path target) throws IOException {
        try (OutputStream out = Files.newOutputStream(target)) {
            byte[] buf = new byte[BUFFER_SIZE];
            long total = 0;
            int read;
            while ((read = in.read(buf)) > 0) {
                total += read;
                if (total > MAX_DOWNLOAD_BYTES) {
                    throw new IOException("响应超过大小上限 " + MAX_DOWNLOAD_BYTES + " 字节");
                }
                out.write(buf, 0, read);
            }
        }
    }

    /** 日志脱敏：只保留 origin+path，抹掉查询串里的签名参数值。 */
    private static String redact(String url) {
        int q = url.indexOf('?');
        return q < 0 ? url : url.substring(0, q) + "?<redacted>";
    }

    /** 根据远端 URL 猜测扩展名，无法识别时返回 {@code "bin"}。 */
    public static String guessExtension(String url) {
        try {
            String path = URI.create(url).getPath();
            int dot = path.lastIndexOf('.');
            if (dot > 0) {
                String ext = path.substring(dot + 1).toLowerCase();
                // 过滤常见合法图片/音频扩展名，避免把 query 串当扩展名
                if (ext.matches("[a-z0-9]{2,5}")) {
                    return ext;
                }
            }
        } catch (Exception ignored) {
        }
        return "bin";
    }
}
