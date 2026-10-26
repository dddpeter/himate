package com.example.digitalemployee.media;

import com.example.digitalemployee.tools.FileStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
 */
@Component
public class MediaStorageService {

    private static final Logger log = LoggerFactory.getLogger(MediaStorageService.class);

    private final FileStorageService fileStorageService;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    public MediaStorageService(FileStorageService fileStorageService) {
        this.fileStorageService = fileStorageService;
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
        String ext = (extension == null || extension.isBlank()) ? "bin" : extension.replace(".", "");
        String filename = UUID.randomUUID() + "." + ext;
        Path target = fileStorageService.resolve(filename);

        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(remoteUrl))
                    .timeout(Duration.ofSeconds(60))
                    .GET()
                    .build();
            HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                log.warn("下载媒体失败 HTTP {}: {}", resp.statusCode(), remoteUrl);
                return null;
            }
            try (InputStream in = resp.body()) {
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            }
            log.info("媒体已本地化: {} → {}", remoteUrl, filename);
            return filename;
        } catch (Exception e) {
            log.warn("下载媒体异常，降级使用远端 URL {}: {}", remoteUrl, e.getMessage());
            return null;
        }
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
