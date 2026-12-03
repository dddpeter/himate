package com.example.digitalemployee.config;

import com.example.digitalemployee.hqai.HqaiHttpClientBuilder;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * LLM 模型 Bean 配置。
 *
 * <p>接入 <b>HQAI 平台</b>（参考《HQAI 平台应用对接指南》）。
 *
 * <h3>直连方案</h3>
 * LangChain4j 的 {@code OpenAiChatModel} 会在 baseUrl 后<b>无条件追加</b>
 * {@code /chat/completions}（字节码硬编码），而 HQAI 透穿（OpenAI 兼容）端点路径固定为
 * {@code /api/v1/ai/chat/passthrough}、不吃这个后缀，因此无法仅靠 {@code .baseUrl()} 直连。
 * <p>解决：注入自定义 {@link HqaiHttpClientBuilder}（实现 LangChain4j 的
 * {@code HttpClientBuilder}），其底层 {@code HqaiHttpClient} 在 HTTP 层
 * <b>整体重写 URL</b> 到 passthrough、并注入 {@code X-API-Key}/{@code X-Secret-Key} 鉴权，
 * 从而绕过路径后缀拼接，无需本地代理转发。
 *
 * <h3>认证方式</h3>
 * {@code hqai.key-id} + {@code hqai.secret-key} 走 {@code X-API-Key}/{@code X-Secret-Key}
 * 自定义头（由 {@code HqaiHttpClient} 注入，非 {@code Authorization: Bearer}）。
 * 未配置凭证时回退 LangChain4j 公共 demo 端点。
 *
 * @see <a href="https://hengqinlife.feishu.cn/docx/UcAHdnc07oFS6dxiLGKcyCZvnrh">HQAI 平台应用对接指南</a>
 */
@Configuration
public class AiConfig {

    private static final Logger log = LoggerFactory.getLogger(AiConfig.class);

    @Value("${hqai.key-id:}")
    private String keyId;

    @Value("${hqai.secret-key:}")
    private String secretKey;

    @Value("${hqai.base-url:https://hqai-gw.e-hqins.com/api/v1/ai/chat/passthrough}")
    private String hqaiBaseUrl;

    private final org.springframework.core.env.Environment env;

    public AiConfig(org.springframework.core.env.Environment env) {
        this.env = env;
    }

    @Value("${hqai.llm.model-name:kimi-k2.6}")
    private String modelName;

    @Value("${hqai.llm.timeout:120s}")
    private Duration timeout;

    /** 按链路读取温度配置（chat/research/docqa/classify），缺省 0.5。 */
    public double temperatureOf(String profile) {
        return switch (profile) {
            case "chat" -> env.getProperty("hqai.profiles.chat.temperature", Double.class, 0.5);
            case "research" -> env.getProperty("hqai.profiles.research.temperature", Double.class, 0.2);
            case "docqa" -> env.getProperty("hqai.profiles.docqa.temperature", Double.class, 0.2);
            case "classify" -> env.getProperty("hqai.profiles.classify.temperature", Double.class, 0.0);
            default -> 0.5;
        };
    }

    /** 是否配置了 HQAI 凭证 */
    private boolean useHqai() {
        return hasText(keyId) && hasText(secretKey);
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    /**
     * 同步聊天模型。
     * <p>HQAI 模式：自定义 {@link HqaiHttpClientBuilder} 在 HTTP 层重写 URL + 注入鉴权，直连 passthrough。
     * <p>温度取对话档（research/docqa/classify 链路通过 @ModelName 或后续请求级参数覆盖）。
     */
    @Bean
    public OpenAiChatModel chatModel() {
        double chatTemp = temperatureOf("chat");
        log.info("LLM 温度分档: chat={} research={} docqa={} classify={}",
                temperatureOf("chat"), temperatureOf("research"),
                temperatureOf("docqa"), temperatureOf("classify"));
        if (useHqai()) {
            log.info("使用 HQAI 透穿接口（自定义 HttpClient 直连）: {} model={} temp={}", hqaiBaseUrl, modelName, chatTemp);
            return OpenAiChatModel.builder()
                    .httpClientBuilder(new HqaiHttpClientBuilder(hqaiBaseUrl, keyId, secretKey))
                    .apiKey("hqai")          // 占位：LangChain4j 要求非 null，真实鉴权由 HqaiHttpClient 注入
                    .modelName(modelName)
                    .temperature(chatTemp)
                    .timeout(timeout)
                    .build();
        }
        log.warn("未配置 HQAI 凭证，回退到 LangChain4j 演示端点（gpt-4o-mini，流式不支持中文）");
        return OpenAiChatModel.builder()
                .baseUrl("http://langchain4j.dev/demo/openai/v1")
                .apiKey("demo")
                .modelName("gpt-4o-mini")
                .temperature(chatTemp)
                .timeout(timeout)
                .build();
    }

    /**
     * 流式聊天模型（自定义 HttpClient 直连 passthrough）。
     */
    @Bean
    public OpenAiStreamingChatModel streamingChatModel() {
        if (useHqai()) {
            log.info("使用 HQAI 透穿接口（流式，自定义 HttpClient 直连）: {} model={} temp={}", hqaiBaseUrl, modelName, temperatureOf("chat"));
            return OpenAiStreamingChatModel.builder()
                    .httpClientBuilder(new HqaiHttpClientBuilder(hqaiBaseUrl, keyId, secretKey))
                    .apiKey("hqai")
                    .modelName(modelName)
                    .temperature(temperatureOf("chat"))
                    .timeout(timeout)
                    .build();
        }
        log.warn("未配置 HQAI 凭证，回退到演示端点（流式不支持中文，将降级为同步+分句推送）");
        return OpenAiStreamingChatModel.builder()
                .baseUrl("http://langchain4j.dev/demo/openai/v1")
                .apiKey("demo")
                .modelName("gpt-4o-mini")
                .timeout(timeout)
                .build();
    }
}
