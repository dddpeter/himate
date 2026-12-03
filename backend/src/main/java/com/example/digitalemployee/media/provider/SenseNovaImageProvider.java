package com.example.digitalemployee.media.provider;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.example.digitalemployee.config.MediaProperties;
import com.example.digitalemployee.media.MediaCapability;
import com.example.digitalemployee.media.MediaProvider;
import com.example.digitalemployee.media.MediaRequest;
import com.example.digitalemployee.media.MediaResult;
import com.example.digitalemployee.tools.FileStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Set;

/**
 * SenseNova（商汤）文生图 Provider。
 *
 * <p>激活条件：{@code media.providers.sensenova.enabled=true}（默认 true）且配置了 api-key。
 * api-key 缺失时仍注册但 {@link #generate} 返回失败结果，便于在日志中提示配置问题。
 *
 * <p>请求体：{@code {model, prompt, size, n, watermark, output_format, prompt_extend}}；
 * 响应体：{@code {data:[{url}]}} 或 {@code {data:[{b64_json}]}}（Base64，直接落盘本地化）。
 * watermark/output_format/prompt_extend 由 request option 或配置 params 提供。
 */
@Component
@ConditionalOnProperty(name = "media.providers.sensenova.enabled", havingValue = "true", matchIfMissing = true)
public class SenseNovaImageProvider implements MediaProvider {

    private static final Logger log = LoggerFactory.getLogger(SenseNovaImageProvider.class);
    private static final String NAME = "sensenova";

    private final MediaProperties properties;
    private final FileStorageService storage;
    /** api-key 未配置时为 true：不注册能力，由 Registry 跳过。 */
    private final boolean missingKey;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    public SenseNovaImageProvider(MediaProperties properties, FileStorageService storage) {
        this.properties = properties;
        this.storage = storage;
        MediaProperties.Provider cfg = properties.provider(NAME);
        this.missingKey = cfg.getApiKey() == null || cfg.getApiKey().isBlank();
        log.info("SenseNovaImageProvider 初始化: enabled={}, apiKey={}, model={}, endpoint={}",
                cfg.isEnabled(), missingKey ? "未配置(能力不注册)" : "已配置", cfg.getModel(), cfg.getEndpoint());
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Set<MediaCapability> capabilities() {
        return missingKey ? Set.of() : Set.of(MediaCapability.IMAGE);
    }

    @Override
    public MediaResult generate(MediaRequest request) {
        MediaProperties.Provider cfg = properties.provider(NAME);
        String apiKey = cfg.getApiKey();
        if (apiKey == null || apiKey.isBlank()) {
            return MediaResult.error(NAME, "未配置 media.providers.sensenova.api-key (SENSENOVA_API_KEY)");
        }

        String prompt = buildPrompt(request);
        String model = request.option("model", cfg.getModel());
        String size = request.option("size", cfg.param("size", "2720x1536"));
        String endpoint = cfg.getEndpoint();

        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("prompt", prompt);
        body.put("size", size);
        body.put("n", 1);
        body.put("watermark", Boolean.parseBoolean(
                request.option("watermark", cfg.param("watermark", "false"))));
        body.put("output_format", request.option("output-format", cfg.param("output-format", "png")));
        body.put("prompt_extend", Boolean.parseBoolean(
                request.option("prompt-extend", cfg.param("prompt-extend", "true"))));

        log.info("SenseNova 画图 [model={} size={}]: {}", model, size, prompt);
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(120)) // 文生图耗时较长
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toJSONString(), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = resp.statusCode();
            String respBody = resp.body();
            if (code < 200 || code >= 300) {
                return MediaResult.error(NAME, "SenseNova HTTP " + code + ": " + respBody);
            }
            JSONObject json = JSON.parseObject(respBody);
            JSONArray data = json.getJSONArray("data");
            if (data == null || data.isEmpty()) {
                return MediaResult.error(NAME, "SenseNova 响应无 data: " + truncate(respBody));
            }
            JSONObject first = data.getJSONObject(0);
            String url = first.getString("url");
            if (url != null && !url.isBlank()) {
                log.info("SenseNova 画图成功(url): {}", url);
                return MediaResult.ok(url, "image", NAME);
            }
            // 部分模型（如 sensechat-embedding 之外的图片模型）返回 b64_json 而非 url：解码落盘
            String b64 = first.getString("b64_json");
            if (b64 != null && !b64.isBlank()) {
                return saveFromBase64(b64);
            }
            return MediaResult.error(NAME, "SenseNova 响应无 url/b64_json: " + truncate(respBody));
        } catch (Exception e) {
            log.error("SenseNova 画图异常", e);
            return MediaResult.error(NAME, "画图失败: " + e.getMessage());
        }
    }

    /** b64_json 响应解码落盘，直接返回本地化结果（无需 Registry 再下载）。 */
    private MediaResult saveFromBase64(String b64) {
        try {
            byte[] png = Base64.getDecoder().decode(b64);
            String filename = storage.store(png, ".png");
            log.info("SenseNova 画图成功(b64_json): {} ({} bytes)", filename, png.length);
            return new MediaResult(true, null, filename, "image", NAME, null);
        } catch (Exception e) {
            log.warn("b64_json 解码落盘失败: {}", e.getMessage());
            return MediaResult.error(NAME, "b64_json 解码失败: " + e.getMessage());
        }
    }

    /** 错误信息中的响应体截断（b64 响应可达数 MB，避免刷爆日志与前端）。 */
    private static String truncate(String body) {
        if (body == null) {
            return "";
        }
        return body.length() <= 200 ? body : body.substring(0, 200) + "...(截断)";
    }

    /** 将用户描述与风格选项拼接为完整 prompt。 */
    private static String buildPrompt(MediaRequest request) {
        String desc = request.prompt();
        if (desc == null || desc.isBlank()) {
            return "";
        }
        String style = request.option("style", "");
        String styleHint = switch (style.toLowerCase()) {
            case "anime" -> "，二次元动漫风格";
            case "sketch" -> "，铅笔素描风格";
            case "realistic" -> "，写实摄影风格";
            default -> "";
        };
        return desc + styleHint;
    }
}
