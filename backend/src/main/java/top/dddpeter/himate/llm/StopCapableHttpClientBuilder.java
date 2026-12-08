package top.dddpeter.himate.llm;

import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.jdk.JdkHttpClient;
import dev.langchain4j.http.client.jdk.JdkHttpClientBuilder;

import java.time.Duration;

/**
 * {@link StopCapableHttpClient} 的构建器：包装 LangChain4j 默认 JDK 客户端
 * （inner=null，行为与不传 {@code httpClientBuilder} 的默认 SPI 路径同构）或既有
 * 自定义客户端构建器（如 HQAI 透穿的 HqaiHttpClientBuilder）。
 *
 * <p>注入方式（模型构建器会先回调 {@link #connectTimeout}/{@link #readTimeout}
 * 再 {@link #build()}，超时同步回填 inner，不改变底层传输配置）：
 * <pre>{@code
 * OpenAiStreamingChatModel.builder().httpClientBuilder(new StopCapableHttpClientBuilder(cancellation))...
 * OpenAiStreamingChatModel.builder().httpClientBuilder(new StopCapableHttpClientBuilder(cancellation, hqaiBuilder))...
 * }</pre>
 */
public final class StopCapableHttpClientBuilder implements HttpClientBuilder {

    private final LlmStreamCancellation cancellation;
    /** 被包装的底层构建器；null=默认 JDK 客户端。 */
    private final HttpClientBuilder inner;
    private Duration connectTimeout;
    private Duration readTimeout;

    public StopCapableHttpClientBuilder(LlmStreamCancellation cancellation) {
        this(cancellation, null);
    }

    public StopCapableHttpClientBuilder(LlmStreamCancellation cancellation, HttpClientBuilder inner) {
        this.cancellation = cancellation;
        this.inner = inner;
    }

    @Override
    public Duration connectTimeout() {
        return connectTimeout;
    }

    @Override
    public StopCapableHttpClientBuilder connectTimeout(Duration connectTimeout) {
        this.connectTimeout = connectTimeout;
        if (inner != null) {
            inner.connectTimeout(connectTimeout);
        }
        return this;
    }

    @Override
    public Duration readTimeout() {
        return readTimeout;
    }

    @Override
    public StopCapableHttpClientBuilder readTimeout(Duration readTimeout) {
        this.readTimeout = readTimeout;
        if (inner != null) {
            inner.readTimeout(readTimeout);
        }
        return this;
    }

    @Override
    public HttpClient build() {
        HttpClient base = inner != null ? inner.build() : defaultJdkClient();
        return new StopCapableHttpClient(base, cancellation);
    }

    /** 复刻默认 SPI 路径的 JDK 客户端（超时仅非空时设置，与 JdkHttpClient 空值容忍一致）。 */
    private HttpClient defaultJdkClient() {
        JdkHttpClientBuilder builder = JdkHttpClient.builder();
        if (connectTimeout != null) {
            builder.connectTimeout(connectTimeout);
        }
        if (readTimeout != null) {
            builder.readTimeout(readTimeout);
        }
        return builder.build();
    }
}
