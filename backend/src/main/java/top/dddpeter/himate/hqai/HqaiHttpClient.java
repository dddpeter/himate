package top.dddpeter.himate.hqai;

import dev.langchain4j.exception.HttpException;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 自定义 LangChain4j {@link HttpClient}，用于直连 <b>HQAI 透穿（OpenAI 兼容）端点</b>。
 *
 * <h3>为何需要自定义</h3>
 * LangChain4j 的 {@code OpenAiChatModel} 会在 {@code baseUrl} 后<b>无条件追加</b>
 * {@code /chat/completions}（字节码硬编码），而 HQAI 的透穿接口路径固定为
 * {@code /api/v1/ai/chat/passthrough}、不吃这个后缀。
 * 因此本实现<b>忽略 LangChain4j 传入的 URL</b>（它拼出的 {@code baseUrl + /chat/completions}），
 * 一律用构造时给定的 {@link #passthroughUrl} 发请求。
 *
 * <h3>认证</h3>
 * 不走 {@code Authorization: Bearer}（HQAI 用自定义鉴权）。每个请求注入：
 * <ul>
 *   <li>{@code X-API-Key} = {@code keyId}</li>
 *   <li>{@code X-Secret-Key} = {@code secretKey}</li>
 * </ul>
 * 其余 header（{@code Content-Type}、{@code Accept}、流式相关）原样转发自 LangChain4j 的请求。
 *
 * <h3>底层传输</h3>
 * 使用 JDK 内置 {@link java.net.http.HttpClient}（零额外依赖）。
 * 同步：{@code send} + {@code BodyHandlers.ofByteArray()}。
 * 流式（SSE）：{@code send} + {@code BodyHandlers.ofInputStream()}，
 *   交由 LangChain4j 自带的 {@link ServerSentEventParser} 逐事件解析。
 *
 * @see HqaiHttpClientBuilder 构造入口
 */
public class HqaiHttpClient implements HttpClient {

    private static final Logger log = LoggerFactory.getLogger(HqaiHttpClient.class);

    private final java.net.http.HttpClient jdkClient;
    private final String passthroughUrl;
    private final String keyId;
    private final String secretKey;
    private final Duration connectTimeout;
    private final Duration readTimeout;

    HqaiHttpClient(String passthroughUrl, String keyId, String secretKey,
                   Duration connectTimeout, Duration readTimeout) {
        this.passthroughUrl = passthroughUrl;
        this.keyId = keyId;
        this.secretKey = secretKey;
        this.connectTimeout = connectTimeout == null ? Duration.ofSeconds(15) : connectTimeout;
        this.readTimeout = readTimeout == null ? Duration.ofSeconds(60) : readTimeout;
        this.jdkClient = java.net.http.HttpClient.newBuilder()
                .connectTimeout(this.connectTimeout)
                .build();
        log.info("HqaiHttpClient 初始化 → {} (connect={} read={})",
                passthroughUrl, this.connectTimeout, this.readTimeout);
    }

    // ======================== 同步 ========================

    @Override
    public SuccessfulHttpResponse execute(HttpRequest request) throws HttpException, RuntimeException {
        try {
            java.net.http.HttpRequest jdkReq = toJdkRequest(request);
            HttpResponse<byte[]> resp = jdkClient.send(jdkReq, HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() >= 400) {
                String body = resp.body() == null ? "" : new String(resp.body());
                throw new HttpException(resp.statusCode(),
                        "HQAI 调用失败 [" + resp.statusCode() + "]: " + truncate(body, 2000));
            }
            return toSuccessfulResponse(resp);
        } catch (HttpException e) {
            throw e;
        } catch (IOException e) {
            throw new RuntimeException("HQAI 同步调用 IO 异常: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("HQAI 同步调用被中断", e);
        }
    }

    // ======================== 流式（SSE） ========================

    @Override
    public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
        java.net.http.HttpRequest jdkReq = toJdkRequest(request);
        try {
            // readTimeout 作为整次请求的超时上限，防止远端 hang 死
            HttpResponse<InputStream> resp = jdkClient.send(jdkReq,
                    HttpResponse.BodyHandlers.ofInputStream());

            if (resp.statusCode() >= 400) {
                String errBody;
                try (InputStream err = resp.body()) {
                    errBody = new String(err.readAllBytes());
                }
                listener.onError(new HttpException(resp.statusCode(),
                        "HQAI 流式调用失败 [" + resp.statusCode() + "]: " + truncate(errBody, 2000)));
                return;
            }

            SuccessfulHttpResponse meta = SuccessfulHttpResponse.builder()
                    .statusCode(resp.statusCode())
                    .headers(toHeaderMap(resp))
                    .build();

            listener.onOpen(meta);
            // parser 驱动 onEvent(...)；IOException 时回调 listener.onError(...)
            parser.parse(resp.body(), listener);
            listener.onClose();
        } catch (HttpException e) {
            listener.onError(e);
        } catch (IOException e) {
            listener.onError(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            listener.onError(e);
        } catch (Throwable t) {
            listener.onError(t);
        }
    }

    // ======================== 请求构建 ========================

    /**
     * 把 LangChain4j 的 {@link HttpRequest} 转成 JDK 请求。
     * <p><b>关键</b>：URL 一律重写为 {@link #passthroughUrl}，丢弃 LangChain4j 拼接的原始 URL。
     */
    private java.net.http.HttpRequest toJdkRequest(HttpRequest request) {
        java.net.http.HttpRequest.Builder b = java.net.http.HttpRequest.newBuilder()
                .uri(URI.create(passthroughUrl))
                .timeout(readTimeout);

        // 透传 LangChain4j 设置的 header（Content-Type / Accept / stream 相关）
        Map<String, List<String>> reqHeaders = request.headers();
        if (reqHeaders != null) {
            for (Map.Entry<String, List<String>> e : reqHeaders.entrySet()) {
                for (String v : e.getValue()) {
                    b.header(e.getKey(), v);
                }
            }
        }
        // 注入 HQAI 鉴权（覆盖任何同名占位头，如 LangChain4j 默认的 Authorization 占位）
        if (keyId != null && !keyId.isBlank()) {
            b.header("X-API-Key", keyId);
        }
        if (secretKey != null && !secretKey.isBlank()) {
            b.header("X-Secret-Key", secretKey);
        }

        String method = request.method() == null ? "POST" : request.method().name();
        String body = request.body();
        java.net.http.HttpRequest.BodyPublisher publisher =
                (body == null || body.isEmpty())
                        ? java.net.http.HttpRequest.BodyPublishers.noBody()
                        : java.net.http.HttpRequest.BodyPublishers.ofString(body);

        switch (method) {
            case "GET" -> b.GET();
            case "DELETE" -> b.DELETE();
            case "POST" -> b.POST(publisher);
            default -> b.method(method, publisher);
        }
        return b.build();
    }

    private SuccessfulHttpResponse toSuccessfulResponse(HttpResponse<byte[]> resp) {
        return SuccessfulHttpResponse.builder()
                .statusCode(resp.statusCode())
                .headers(toHeaderMap(resp))
                .body(resp.body())
                .build();
    }

    /**
     * JDK response header（{@code Map<String,List<String>>}）转 LangChain4j 期望的同构结构。
     * 过滤掉 JDK 自动注入的 null key（connection-level headers）。
     */
    private static Map<String, List<String>> toHeaderMap(HttpResponse<?> resp) {
        Map<String, List<String>> out = new HashMap<>();
        for (Map.Entry<String, List<String>> e : resp.headers().map().entrySet()) {
            if (e.getKey() != null) {
                out.put(e.getKey(), new ArrayList<>(e.getValue()));
            }
        }
        return out;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "...(truncated)";
    }
}
