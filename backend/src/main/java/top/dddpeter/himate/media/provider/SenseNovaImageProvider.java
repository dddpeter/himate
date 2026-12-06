package top.dddpeter.himate.media.provider;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import top.dddpeter.himate.media.MediaCapability;
import top.dddpeter.himate.media.MediaProvider;
import top.dddpeter.himate.media.MediaProviderEntity;
import top.dddpeter.himate.media.MediaRequest;
import top.dddpeter.himate.media.MediaResult;
import top.dddpeter.himate.tools.FileStorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Set;

/**
 * SenseNova（商汤）文生图 Provider（PLAN-MEDIA-UI R1 工厂产物）。
 *
 * <p>不再是 Spring Bean：由 {@link SenseNovaImageProviderFactory} 按 {@code media_providers}
 * 表实例配置构建，同名厂商可配多个实例（不同账号/Key）。apiKey 缺失时仍构建但
 * {@link #capabilities()} 返回空集，由 Registry 跳过注册（「为什么画不了图」在界面在线测试可见）。
 *
 * <p>请求体：{@code {model, prompt, size, n, watermark, output_format, prompt_extend}}；
 * 响应体：{@code {data:[{url}]}} 或 {@code {data:[{b64_json}]}}（Base64，直接落盘本地化）。
 */
public class SenseNovaImageProvider implements MediaProvider {

    private static final Logger log = LoggerFactory.getLogger(SenseNovaImageProvider.class);
    /** 厂商类型标识（与 {@code media_providers.type} 对应）。 */
    public static final String TYPE = "sensenova";

    /**
     * 进程级共享 HttpClient（线程安全，官方推荐复用）。不能每实例新建：实例随 Registry
     * reload 频繁重建（设置里每次保存/启停/删除都触发），HttpClient 不 close 则内部
     * selector 线程滞留，线程数随编辑操作单调增长。
     */
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private final MediaProviderEntity entity;
    private final FileStorageService storage;
    /** api-key 未配置或实例禁用时为 true：不注册能力，由 Registry 跳过。 */
    private final boolean missingKey;

    public SenseNovaImageProvider(MediaProviderEntity entity, FileStorageService storage) {
        this.entity = entity;
        this.storage = storage;
        this.missingKey = !entity.enabled()
                || entity.apiKey() == null || entity.apiKey().isBlank();
        log.info("SenseNovaImageProvider 构建: id={}, enabled={}, apiKey={}, model={}, endpoint={}",
                entity.id(), entity.enabled(),
                missingKey && entity.enabled() ? "未配置(能力不注册)" : (missingKey ? "实例禁用" : "已配置"),
                entity.model(), entity.endpoint());
    }

    @Override
    public String name() {
        // 多实例语义：name = 实例 id（如 sensenova-2）
        return entity.id();
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public int priority() {
        return entity.priority();
    }

    @Override
    public Set<MediaCapability> capabilities() {
        return missingKey ? Set.of() : Set.of(MediaCapability.IMAGE);
    }

    /** 在线测试/界面展示用：实例是否已配好 Key 且启用。 */
    public boolean configured() {
        return entity.enabled() && entity.apiKey() != null && !entity.apiKey().isBlank();
    }

    @Override
    public MediaResult generate(MediaRequest request) {
        String apiKey = entity.apiKey();
        if (apiKey == null || apiKey.isBlank()) {
            return MediaResult.error(entity.id(), "实例 [" + entity.id() + "] 未配置 api-key（设置 → 媒体）");
        }
        if (!entity.enabled()) {
            return MediaResult.error(entity.id(), "实例 [" + entity.id() + "] 已禁用");
        }

        String prompt = buildPrompt(request);
        String model = request.option("model", entity.model());
        String size = request.option("size", entity.param("size", "2720x1536"));
        String endpoint = entity.endpoint();

        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("prompt", prompt);
        body.put("size", size);
        body.put("n", 1);
        body.put("watermark", Boolean.parseBoolean(
                request.option("watermark", entity.param("watermark", "false"))));
        body.put("output_format", request.option("output-format", entity.param("output-format", "png")));
        body.put("prompt_extend", Boolean.parseBoolean(
                request.option("prompt-extend", entity.param("prompt-extend", "true"))));

        log.debug("SenseNova 画图 [id={} model={} size={}]: {}", entity.id(), model, size, prompt);
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(120)) // 文生图耗时较长
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toJSONString(), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp =
                HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = resp.statusCode();
            String respBody = resp.body();
            if (code < 200 || code >= 300) {
                // 错误体一并截断：厂商网关故障时常返回大段 HTML 错误页，整段进 errorMessage 会刷爆日志与前端
                return MediaResult.error(entity.id(), "SenseNova HTTP " + code + ": " + truncate(respBody));
            }
            JSONObject json = JSON.parseObject(respBody);
            JSONArray data = json.getJSONArray("data");
            if (data == null || data.isEmpty()) {
                return MediaResult.error(entity.id(), "SenseNova 响应无 data: " + truncate(respBody));
            }
            JSONObject first = data.getJSONObject(0);
            String url = first.getString("url");
            if (url != null && !url.isBlank()) {
                log.debug("SenseNova 画图成功(url): {}", url);
                return MediaResult.ok(url, "image", entity.id());
            }
            // 部分模型返回 b64_json 而非 url：解码落盘
            String b64 = first.getString("b64_json");
            if (b64 != null && !b64.isBlank()) {
                return saveFromBase64(b64);
            }
            return MediaResult.error(entity.id(), "SenseNova 响应无 url/b64_json: " + truncate(respBody));
        } catch (Exception e) {
            log.error("SenseNova 画图异常", e);
            return MediaResult.error(entity.id(), "画图失败: " + e.getMessage());
        }
    }

    /** b64_json 响应解码落盘，直接返回本地化结果（无需 Registry 再下载）。 */
    private MediaResult saveFromBase64(String b64) {
        try {
            byte[] png = Base64.getDecoder().decode(b64);
            String filename = storage.store(png, ".png");
            log.debug("SenseNova 画图成功(b64_json): {} ({} bytes)", filename, png.length);
            return new MediaResult(true, null, filename, "image", entity.id(), null);
        } catch (Exception e) {
            log.warn("b64_json 解码落盘失败: {}", e.getMessage());
            return MediaResult.error(entity.id(), "b64_json 解码失败: " + e.getMessage());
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
