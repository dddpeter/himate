package top.dddpeter.himate.config;

import top.dddpeter.himate.hqai.HqaiHttpClientBuilder;
import dev.langchain4j.model.anthropic.AnthropicChatModel;
import dev.langchain4j.model.anthropic.AnthropicStreamingChatModel;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * LLM 模型 Bean 配置，三级回退：
 * <ol>
 *   <li><b>通用模式</b>：配置 {@code llm.api-key} 后生效，双协议可选——
 *       {@code openai}（OpenAI 兼容：OpenAI/DeepSeek/vLLM/OneAPI/硅基流动等）或
 *       {@code anthropic}（Anthropic 协议：Claude/兼容网关）；</li>
 *   <li><b>HQAI 模式</b>：配置 {@code hqai.key-id}/{@code hqai.secret-key} 后生效，
 *       经自定义 {@link HqaiHttpClientBuilder} 直连透穿端点；</li>
 *   <li><b>Demo 模式</b>：全部未配置时回退 LangChain4j 公共演示端点。</li>
 * </ol>
 *
 * <h3>HQAI 直连原理</h3>
 * LangChain4j 的 {@code OpenAiChatModel} 会在 baseUrl 后<b>无条件追加</b>
 * {@code /chat/completions}（字节码硬编码），而 HQAI 透穿（OpenAI 兼容）端点路径固定为
 * {@code /api/v1/ai/chat/passthrough}、不吃这个后缀，因此无法仅靠 {@code .baseUrl()} 直连。
 * {@code HqaiHttpClient} 在 HTTP 层<b>整体重写 URL</b> 到 passthrough、并注入
 * {@code X-API-Key}/{@code X-Secret-Key} 鉴权，绕过路径后缀拼接。
 *
 * @see <a href="https://hengqinlife.feishu.cn/docx/UcAHdnc07oFS6dxiLGKcyCZvnrh">HQAI 平台应用对接指南</a>
 */
@Configuration
public class AiConfig {

    private static final Logger log = LoggerFactory.getLogger(AiConfig.class);

    private final org.springframework.core.env.Environment env;

    public AiConfig(org.springframework.core.env.Environment env) {
        this.env = env;
    }

    // ---- 通用模式（OpenAI 兼容 / Anthropic）----
    @Value("${llm.provider:openai}")
    private String llmProvider;

    @Value("${llm.base-url:}")
    private String llmBaseUrl;

    @Value("${llm.api-key:}")
    private String llmApiKey;

    @Value("${llm.model:}")
    private String llmModel;

    @Value("${llm.max-tokens:4096}")
    private Integer llmMaxTokens;

    @Value("${llm.timeout:120s}")
    private Duration llmTimeout;

    // ---- HQAI 模式 ----
    @Value("${hqai.key-id:}")
    private String keyId;

    @Value("${hqai.secret-key:}")
    private String secretKey;

    @Value("${hqai.base-url:https://hqai-gw.e-hqins.com/api/v1/ai/chat/passthrough}")
    private String hqaiBaseUrl;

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

    /** 通用模式选择协议：openai（默认）/ anthropic，其余值启动即失败。 */
    private boolean useAnthropic() {
        if ("openai".equalsIgnoreCase(llmProvider)) {
            return false;
        }
        if ("anthropic".equalsIgnoreCase(llmProvider)) {
            return true;
        }
        throw new IllegalStateException("llm.provider 仅支持 openai / anthropic，当前值: " + llmProvider);
    }

    @Bean
    public ChatModel chatModel() {
        log.info("LLM 温度分档: chat={} research={} docqa={} classify={}",
                temperatureOf("chat"), temperatureOf("research"),
                temperatureOf("docqa"), temperatureOf("classify"));
        if (hasText(llmApiKey)) {
            return buildChatModel();
        }
        if (useHqai()) {
            log.info("LLM 走 HQAI 透穿接口（自定义 HttpClient 直连）: {} model={}", hqaiBaseUrl, modelName);
            return OpenAiChatModel.builder()
                    .httpClientBuilder(new HqaiHttpClientBuilder(hqaiBaseUrl, keyId, secretKey))
                    .apiKey("hqai")          // 占位：LangChain4j 要求非 null，真实鉴权由 HqaiHttpClient 注入
                    .modelName(modelName)
                    .temperature(temperatureOf("chat"))
                    .timeout(timeout)
                    .build();
        }
        log.warn("未配置 llm.api-key / HQAI 凭证，回退到 LangChain4j 演示端点（gpt-4o-mini，流式不支持中文）");
        return OpenAiChatModel.builder()
                .baseUrl("http://langchain4j.dev/demo/openai/v1")
                .apiKey("demo")
                .modelName("gpt-4o-mini")
                .temperature(temperatureOf("chat"))
                .timeout(timeout)
                .build();
    }

    @Bean
    public StreamingChatModel streamingChatModel() {
        if (hasText(llmApiKey)) {
            return buildStreamingChatModel();
        }
        if (useHqai()) {
            log.info("LLM 走 HQAI 透穿接口（流式，自定义 HttpClient 直连）: {} model={}", hqaiBaseUrl, modelName);
            return OpenAiStreamingChatModel.builder()
                    .httpClientBuilder(new HqaiHttpClientBuilder(hqaiBaseUrl, keyId, secretKey))
                    .apiKey("hqai")
                    .modelName(modelName)
                    .temperature(temperatureOf("chat"))
                    .timeout(timeout)
                    .build();
        }
        log.warn("未配置 llm.api-key / HQAI 凭证，回退到演示端点（流式不支持中文，将降级为同步+分句推送）");
        return OpenAiStreamingChatModel.builder()
                .baseUrl("http://langchain4j.dev/demo/openai/v1")
                .apiKey("demo")
                .modelName("gpt-4o-mini")
                .timeout(timeout)
                .build();
    }

    /** 通用模式：OpenAI 兼容协议。 */
    private ChatModel buildChatModel() {
        requireModel();
        if (useAnthropic()) {
            log.info("LLM 通用模式 [anthropic 协议]: base-url={} model={} max-tokens={}",
                    defaultUrl(llmBaseUrl, "https://api.anthropic.com"), llmModel, llmMaxTokens);
            var builder = AnthropicChatModel.builder()
                    .apiKey(llmApiKey)
                    .modelName(llmModel)
                    .temperature(temperatureOf("chat"))
                    .maxTokens(llmMaxTokens)
                    .timeout(llmTimeout);
            if (hasText(llmBaseUrl)) {
                builder.baseUrl(llmBaseUrl);
            }
            return builder.build();
        }
        log.info("LLM 通用模式 [OpenAI 兼容协议]: base-url={} model={}",
                defaultUrl(llmBaseUrl, "https://api.openai.com/v1"), llmModel);
        var builder = OpenAiChatModel.builder()
                .apiKey(llmApiKey)
                .modelName(llmModel)
                .temperature(temperatureOf("chat"))
                .timeout(llmTimeout);
        if (hasText(llmBaseUrl)) {
            builder.baseUrl(llmBaseUrl);
        }
        return builder.build();
    }

    /** 通用模式：流式，协议同上。 */
    private StreamingChatModel buildStreamingChatModel() {
        requireModel();
        if (useAnthropic()) {
            log.info("LLM 通用模式 [anthropic 协议]（流式）: model={}", llmModel);
            var builder = AnthropicStreamingChatModel.builder()
                    .apiKey(llmApiKey)
                    .modelName(llmModel)
                    .temperature(temperatureOf("chat"))
                    .maxTokens(llmMaxTokens)
                    .timeout(llmTimeout);
            if (hasText(llmBaseUrl)) {
                builder.baseUrl(llmBaseUrl);
            }
            return builder.build();
        }
        log.info("LLM 通用模式 [OpenAI 兼容协议]（流式）: base-url={} model={}",
                defaultUrl(llmBaseUrl, "https://api.openai.com/v1"), llmModel);
        var builder = OpenAiStreamingChatModel.builder()
                .apiKey(llmApiKey)
                .modelName(llmModel)
                .temperature(temperatureOf("chat"))
                .timeout(llmTimeout);
        if (hasText(llmBaseUrl)) {
            builder.baseUrl(llmBaseUrl);
        }
        return builder.build();
    }

    private void requireModel() {
        if (!hasText(llmModel)) {
            throw new IllegalStateException("已配置 llm.api-key 但缺少 llm.model，请指定模型名（如 gpt-4o-mini / deepseek-chat / claude-sonnet-4-5）");
        }
    }

    private static String defaultUrl(String url, String fallback) {
        return hasText(url) ? url : fallback;
    }
}
