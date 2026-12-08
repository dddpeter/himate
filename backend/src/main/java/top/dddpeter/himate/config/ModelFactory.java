package top.dddpeter.himate.config;

import dev.langchain4j.model.anthropic.AnthropicChatModel;
import dev.langchain4j.model.anthropic.AnthropicStreamingChatModel;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.hqai.HqaiHttpClientBuilder;
import top.dddpeter.himate.llm.LlmCallLogListener;
import top.dddpeter.himate.llm.LlmStreamCancellation;
import top.dddpeter.himate.llm.SelfHealingChatModel;
import top.dddpeter.himate.llm.SelfHealingStreamingChatModel;
import top.dddpeter.himate.llm.StopCapableHttpClientBuilder;
import top.dddpeter.himate.model.ModelProfile;

import java.time.Duration;
import java.util.List;

/**
 * 按档案动态构建模型实例（启动期与运行时唯一构建入口）。
 *
 * <ul>
 *   <li>openai：OpenAI 兼容（OpenAI/DeepSeek/vLLM/OneAPI 等），baseUrl 留空用官方默认；</li>
 *   <li>anthropic：Claude 协议，maxTokens 缺省 4096；</li>
 *   <li>hqai：凭证走服务端 env（keyId+secretKey 双凭证，单 apiKey 字段装不下），档案只存模型名；</li>
 *   <li>demo：langchain4j 公共演示端点（无凭证兜底，流式不支持中文）。</li>
 * </ul>
 *
 * <p>温度统一取 chat 档；research/docqa 链路由 chatRequestTransformer 覆盖。
 */
@Slf4j
@Component
public class ModelFactory {

    private static final int ANTHROPIC_DEFAULT_MAX_TOKENS = 4096;
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(15);

    private final AiConfig aiConfig;
    private final LlmStreamCancellation llmCancellation;
    private final String hqaiBaseUrl;
    private final String hqaiKeyId;
    private final String hqaiSecretKey;
    private final boolean llmCallLog;

    public ModelFactory(LlmStreamCancellation llmCancellation,
                        AiConfig aiConfig,
                        @Value("${hqai.base-url:https://hqai-gw.e-hqins.com/api/v1/ai/chat/passthrough}") String hqaiBaseUrl,
                        @Value("${hqai.key-id:}") String hqaiKeyId,
                        @Value("${hqai.secret-key:}") String hqaiSecretKey,
                        @Value("${himate.llm.call-log:true}") boolean llmCallLog) {
        this.aiConfig = aiConfig;
        this.llmCancellation = llmCancellation;
        this.hqaiBaseUrl = hqaiBaseUrl;
        this.hqaiKeyId = hqaiKeyId;
        this.hqaiSecretKey = hqaiSecretKey;
        this.llmCallLog = llmCallLog;
    }

    /** 按档案构建同步模型。 */
    public ChatModel chatModelOf(ModelProfile p) {
        double temperature = aiConfig.temperatureOf("chat");
        return heal( switch (protocolOf(p)) {
            case ModelProfile.PROTOCOL_OPENAI -> {
                var builder = OpenAiChatModel.builder()
                        .apiKey(p.getApiKey())
                        .modelName(p.getModel())
                        .temperature(temperature)
                        // 上游 reasoning 内容映射进 AiMessage.thinking（默认 false 时被静默丢弃）
                        .returnThinking(true)
                        // 真停止：HttpClient 层截获 SSE 取消句柄（同步路径仅消费武装标记防串流）
                        .httpClientBuilder(new StopCapableHttpClientBuilder(llmCancellation))
                        .timeout(DEFAULT_TIMEOUT)
                        .listeners(callLogListeners(p));
                if (hasText(p.getBaseUrl())) {
                    builder.baseUrl(p.getBaseUrl());
                }
                yield builder.build();
            }
            case ModelProfile.PROTOCOL_ANTHROPIC -> {
                var builder = AnthropicChatModel.builder()
                        .apiKey(p.getApiKey())
                        .modelName(p.getModel())
                        .temperature(temperature)
                        .maxTokens(p.getMaxTokens() != null ? p.getMaxTokens() : ANTHROPIC_DEFAULT_MAX_TOKENS)
                        // 响应里的 thinking 块映射进 AiMessage.thinking（默认 false 时被静默丢弃）
                        .returnThinking(true)
                        // 真停止：HttpClient 层截获 SSE 取消句柄（同步路径仅消费武装标记防串流）
                        .httpClientBuilder(new StopCapableHttpClientBuilder(llmCancellation))
                        .timeout(DEFAULT_TIMEOUT)
                        .listeners(callLogListeners(p));
                if (hasText(p.getBaseUrl())) {
                    builder.baseUrl(p.getBaseUrl());
                }
                yield builder.build();
            }
            case ModelProfile.PROTOCOL_HQAI -> hqaiChatModel(p, temperature, DEFAULT_TIMEOUT, callLogListeners(p));
            case ModelProfile.PROTOCOL_DEMO -> aiConfig.demoChatModel();
            default -> throw new IllegalArgumentException("未知协议: " + p.getProtocol());
        }, p);
    }

    /** 按档案构建流式模型；档案关闭流式时返回 null（由 Registry 回退同步链路）。 */
    public StreamingChatModel streamingChatModelOf(ModelProfile p) {
        if (p != null && !p.streamingEnabled()) {
            return null;
        }
        double temperature = aiConfig.temperatureOf("chat");
        return heal( switch (protocolOf(p)) {
            case ModelProfile.PROTOCOL_OPENAI -> {
                var builder = OpenAiStreamingChatModel.builder()
                        .apiKey(p.getApiKey())
                        .modelName(p.getModel())
                        .temperature(temperature)
                        // 上游 reasoning 增量映射到 onPartialThinking（默认 false 时不回调，思考流被静默丢弃）
                        .returnThinking(true)
                        // 真停止：SSE parsingHandle 按会话登记，cancelStream 物理掐断在途生成
                        .httpClientBuilder(new StopCapableHttpClientBuilder(llmCancellation))
                        .timeout(DEFAULT_TIMEOUT)
                        .listeners(callLogListeners(p));
                if (hasText(p.getBaseUrl())) {
                    builder.baseUrl(p.getBaseUrl());
                }
                yield builder.build();
            }
            case ModelProfile.PROTOCOL_ANTHROPIC -> {
                var builder = AnthropicStreamingChatModel.builder()
                        .apiKey(p.getApiKey())
                        .modelName(p.getModel())
                        .temperature(temperature)
                        .maxTokens(p.getMaxTokens() != null ? p.getMaxTokens() : ANTHROPIC_DEFAULT_MAX_TOKENS)
                        // 响应 thinking 增量映射到 onPartialThinking（默认 false 时不回调）
                        .returnThinking(true)
                        // 真停止：SSE parsingHandle 按会话登记，cancelStream 物理掐断在途生成
                        .httpClientBuilder(new StopCapableHttpClientBuilder(llmCancellation))
                        .timeout(DEFAULT_TIMEOUT)
                        .listeners(callLogListeners(p));
                if (hasText(p.getBaseUrl())) {
                    builder.baseUrl(p.getBaseUrl());
                }
                yield builder.build();
            }
            case ModelProfile.PROTOCOL_HQAI ->
                    hqaiStreamingChatModel(p, temperature, DEFAULT_TIMEOUT, callLogListeners(p));
            case ModelProfile.PROTOCOL_DEMO -> aiConfig.demoStreamingChatModel();
            default -> throw new IllegalArgumentException("未知协议: " + p.getProtocol());
        }, p);
    }

    /**
     * 正式档案包上自愈装饰器：出站消息净化 + 消息参数类错误（智谱 1214 等）自动修复重试。
     * demo 端点不包（公共演示端点，行为保持原样）；连通性测试不包（单次短调用，失败就该直出）。
     */
    private static ChatModel heal(ChatModel raw, ModelProfile p) {
        return ModelProfile.PROTOCOL_DEMO.equals(protocolOf(p)) ? raw : new SelfHealingChatModel(raw);
    }

    private StreamingChatModel heal(StreamingChatModel raw, ModelProfile p) {
        return ModelProfile.PROTOCOL_DEMO.equals(protocolOf(p)) ? raw
                : new SelfHealingStreamingChatModel(raw, llmCancellation);
    }

    /** 档案是否可走流式：档案 streaming 开关关闭、或 demo 档案（流式返回 '?'）均需降级为同步分句推送。null=默认档案，按 DB 指针判定。 */
    public boolean streamingCapable(ModelProfile p) {
        ModelProfile effective = p != null ? p : aiConfig.defaultProfile();
        if (effective == null) {
            return false;
        }
        if (!effective.streamingEnabled()) {
            return false;
        }
        return !ModelProfile.PROTOCOL_DEMO.equals(protocolOf(effective));
    }

    /** 连通性测试专用：短超时、低 maxTokens。 */
    public ChatModel testChatModel(ModelProfile p) {
        return switch (protocolOf(p)) {
            case ModelProfile.PROTOCOL_OPENAI -> {
                var builder = OpenAiChatModel.builder()
                        .apiKey(p.getApiKey())
                        .modelName(p.getModel())
                        .temperature(0.0)
                        .timeout(TEST_TIMEOUT);
                if (hasText(p.getBaseUrl())) {
                    builder.baseUrl(p.getBaseUrl());
                }
                yield builder.build();
            }
            case ModelProfile.PROTOCOL_ANTHROPIC -> {
                var builder = AnthropicChatModel.builder()
                        .apiKey(p.getApiKey())
                        .modelName(p.getModel())
                        .temperature(0.0)
                        .maxTokens(64)
                        .timeout(TEST_TIMEOUT);
                if (hasText(p.getBaseUrl())) {
                    builder.baseUrl(p.getBaseUrl());
                }
                yield builder.build();
            }
            case ModelProfile.PROTOCOL_HQAI -> hqaiChatModel(p, 0.0, TEST_TIMEOUT, List.of());
            case ModelProfile.PROTOCOL_DEMO -> aiConfig.demoChatModel();
            default -> throw new IllegalArgumentException("未知协议: " + p.getProtocol());
        };
    }

    /** 档案保存前校验：协议合法、openai/anthropic 必填 apiKey+model。 */
    public void validate(ModelProfile p) {
        switch (protocolOf(p)) {
            case ModelProfile.PROTOCOL_HQAI, ModelProfile.PROTOCOL_DEMO -> { /* 凭证/端点走服务端，无需校验 */ }
            case ModelProfile.PROTOCOL_OPENAI, ModelProfile.PROTOCOL_ANTHROPIC -> {
                if (!hasText(p.getApiKey())) {
                    throw new IllegalArgumentException("apiKey 不能为空");
                }
                if (!hasText(p.getModel())) {
                    throw new IllegalArgumentException("model 不能为空");
                }
            }
            default -> throw new IllegalArgumentException("protocol 仅支持 openai / anthropic / hqai / demo");
        }
        if (!hasText(p.getName())) {
            throw new IllegalArgumentException("档案名称不能为空");
        }
    }

    private static String protocolOf(ModelProfile p) {
        return p.getProtocol() == null ? "" : p.getProtocol().toLowerCase();
    }

    /**
     * 大模型调用日志监听器（{@code himate.llm.call-log}，默认开）：正式模型每次请求一行流水
     * （档案/协议/模型/耗时/token），见 {@link LlmCallLogListener}。关闭时返回空表不挂载。
     * demo 预构建实例与连通性测试模型不挂（短调直出，保持原样）。
     */
    private List<ChatModelListener> callLogListeners(ModelProfile p) {
        return llmCallLog ? List.of(new LlmCallLogListener(p.getId(), protocolOf(p))) : List.of();
    }

    private ChatModel hqaiChatModel(ModelProfile p, double temperature, Duration timeout,
                                    List<ChatModelListener> listeners) {
        String[] creds = hqaiCredentialsOf(p);
        return OpenAiChatModel.builder()
                .httpClientBuilder(new StopCapableHttpClientBuilder(llmCancellation,
                        new HqaiHttpClientBuilder(hqaiBaseUrl, creds[0], creds[1])))
                .apiKey("hqai")          // 占位：LangChain4j 要求非 null，真实鉴权由 HqaiHttpClient 注入
                .modelName(hasText(p.getModel()) ? p.getModel() : "kimi-k2.6")
                .temperature(temperature)
                .returnThinking(true)    // 同 openai 协议：reasoning 映射进 AiMessage.thinking
                .timeout(timeout)
                .listeners(listeners)
                .build();
    }

    private StreamingChatModel hqaiStreamingChatModel(ModelProfile p, double temperature, Duration timeout,
                                                      List<ChatModelListener> listeners) {
        String[] creds = hqaiCredentialsOf(p);
        return OpenAiStreamingChatModel.builder()
                // 真停止：SSE parsingHandle 按会话登记（HQAI 传输层同样走标准 parser/context 协议）
                .httpClientBuilder(new StopCapableHttpClientBuilder(llmCancellation,
                        new HqaiHttpClientBuilder(hqaiBaseUrl, creds[0], creds[1])))
                .apiKey("hqai")
                .modelName(hasText(p.getModel()) ? p.getModel() : "kimi-k2.6")
                .temperature(temperature)
                .returnThinking(true)    // 同 openai 协议：reasoning 增量映射到 onPartialThinking
                .timeout(timeout)
                .listeners(listeners)
                .build();
    }

    /**
     * HQAI 凭证解析（PLAN-MEDIA-UI R3）：档案自带 keyId/secretKey 优先（DB 事实源），
     * 未配置时回退服务端 env（旧升级路径向后兼容）。
     *
     * @return [keyId, secretKey]
     */
    private String[] hqaiCredentialsOf(ModelProfile p) {
        String keyId = hasText(p.getKeyId()) ? p.getKeyId() : hqaiKeyId;
        String secret = hasText(p.getSecretKey()) ? p.getSecretKey() : hqaiSecretKey;
        return new String[]{keyId, secret};
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
