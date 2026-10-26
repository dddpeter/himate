package com.example.digitalemployee.hqai;

import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;

import java.time.Duration;

/**
 * {@link HqaiHttpClient} 的构建器，实现 LangChain4j 的 {@link HttpClientBuilder} 接口。
 *
 * <p>由 {@code AiConfig} 创建并通过
 * {@code OpenAiChatModel.builder().httpClientBuilder(this).build()} 注入。
 * LangChain4j 内部会调用 {@link #connectTimeout(Duration)} / {@link #readTimeout(Duration)}
 * 设置默认超时，然后 {@link #build()}。
 *
 * <p>{@code passthroughUrl} / {@code keyId} / {@code secretKey} 必须在 {@code build()} 前
 * 由本类构造器设定（来自应用配置），其余两个超时由 LangChain4j 注入。
 */
public class HqaiHttpClientBuilder implements HttpClientBuilder {

    private final String passthroughUrl;
    private final String keyId;
    private final String secretKey;
    private Duration connectTimeout;
    private Duration readTimeout;

    public HqaiHttpClientBuilder(String passthroughUrl, String keyId, String secretKey) {
        this.passthroughUrl = passthroughUrl;
        this.keyId = keyId;
        this.secretKey = secretKey;
    }

    @Override
    public Duration connectTimeout() {
        return connectTimeout;
    }

    @Override
    public HqaiHttpClientBuilder connectTimeout(Duration connectTimeout) {
        this.connectTimeout = connectTimeout;
        return this;
    }

    @Override
    public Duration readTimeout() {
        return readTimeout;
    }

    @Override
    public HqaiHttpClientBuilder readTimeout(Duration readTimeout) {
        this.readTimeout = readTimeout;
        return this;
    }

    @Override
    public HttpClient build() {
        return new HqaiHttpClient(passthroughUrl, keyId, secretKey, connectTimeout, readTimeout);
    }
}
