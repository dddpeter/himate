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
import top.dddpeter.himate.db.LlmUsageStatsStore;
import top.dddpeter.himate.hqai.HqaiHttpClientBuilder;
import top.dddpeter.himate.llm.LlmCallLogListener;
import top.dddpeter.himate.llm.LlmStreamCancellation;
import top.dddpeter.himate.llm.SelfHealingChatModel;
import top.dddpeter.himate.llm.SelfHealingStreamingChatModel;
import top.dddpeter.himate.llm.StopCapableHttpClientBuilder;
import top.dddpeter.himate.llm.UsageAnchorListener;
import top.dddpeter.himate.model.ModelProfile;
import top.dddpeter.himate.service.AssistantRegistry;

import java.time.Duration;
import java.util.List;
import java.util.Map;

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
 *
 * <p>输出上限（maxTokens）四条协议链路都必须有值（pi 同款结构保护）：复读/退化生成烧到上限
 * 即停，最坏损失一次 maxTokens，不再无界——2026-12-12 事故：openai 分支漏传，弱模型复读烧
 * 5.7 万字符才被强停。openai/hqai 缺省 32768（思考模型的 reasoning tokens 计入 max_tokens，
 * 8192 会被思考吃光致正文零输出），档案显式配置优先。
 */
@Slf4j
@Component
public class ModelFactory {

    private static final int ANTHROPIC_DEFAULT_MAX_TOKENS = 4096;
    /** OpenAI 兼容协议输出上限缺省值：思考模型 reasoning 计入 max_tokens，8192 会被思考吃光
     *  （2026-12-15 实测 7 次 output==reasoning 打满、正文零输出 → 用户看到空回复），放宽到 32768。 */
    private static final int OPENAI_DEFAULT_MAX_TOKENS = 32768;
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(120);
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(15);

    private final AiConfig aiConfig;
    private final LlmStreamCancellation llmCancellation;
    private final LlmUsageStatsStore usageStatsStore;
    private final String hqaiBaseUrl;
    private final String hqaiKeyId;
    private final String hqaiSecretKey;
    private final boolean llmCallLog;
    /** AssistantRegistry 懒引用（用量锚点路由用；构造期只注入 provider 不触发创建，无循环依赖）。 */
    private final org.springframework.beans.factory.ObjectProvider<AssistantRegistry> assistantRegistryProvider;

    /** 瞬态重试策略与重试事件通道（PLAN-AUTO-PLAN-EXECUTE T6）：可选字段注入，不破坏既有构造点；无 Bean 走内置默认。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.llm.LlmTransientRetry llmTransientRetry;

    public ModelFactory(LlmStreamCancellation llmCancellation,
                        AiConfig aiConfig,
                        LlmUsageStatsStore usageStatsStore,
                        org.springframework.beans.factory.ObjectProvider<AssistantRegistry> assistantRegistryProvider,
                        @Value("${hqai.base-url:https://hqai-gw.e-hqins.com/api/v1/ai/chat/passthrough}") String hqaiBaseUrl,
                        @Value("${hqai.key-id:}") String hqaiKeyId,
                        @Value("${hqai.secret-key:}") String hqaiSecretKey,
                        @Value("${himate.llm.call-log:true}") boolean llmCallLog) {
        this.aiConfig = aiConfig;
        this.llmCancellation = llmCancellation;
        this.usageStatsStore = usageStatsStore;
        this.assistantRegistryProvider = assistantRegistryProvider;
        this.hqaiBaseUrl = hqaiBaseUrl;
        this.hqaiKeyId = hqaiKeyId;
        this.hqaiSecretKey = hqaiSecretKey;
        this.llmCallLog = llmCallLog;
    }

    /** 按档案构建同步模型。 */
    public ChatModel chatModelOf(ModelProfile p) {
        return chatModelOf(p, null);
    }

    /**
     * 按档案构建同步模型，追加额外监听器（PLAN-SUBAGENT-VISUAL）。
     *
     * <p>子代理用它挂轮次监听器，把每轮模型输出转发到主会话 SSE——不改流式链路，
     * 不动 langchain4j 的 TokenStream 结构，只是多一个旁路观察者。
     *
     * @param extraListeners 追加监听器；null/空则不加
     */
    public ChatModel chatModelWith(ModelProfile p, List<ChatModelListener> extraListeners) {
        if (extraListeners == null || extraListeners.isEmpty()) {
            return chatModelOf(p, (String) null);
        }
        List<ChatModelListener> merged = new java.util.ArrayList<>(callLogListeners(p));
        merged.addAll(extraListeners);
        return chatModelWithListeners(p, merged);
    }

    /** 按档案构建同步模型（指定监听器集合）。 */
    private ChatModel chatModelWithListeners(ModelProfile p, List<ChatModelListener> listeners) {
        double temperature = aiConfig.temperatureOf("chat");
        return heal( switch (protocolOf(p)) {
            case ModelProfile.PROTOCOL_OPENAI -> {
                var builder = OpenAiChatModel.builder()
                        .apiKey(p.getApiKey())
                        .modelName(p.getModel())
                        .temperature(temperature)
                        .maxTokens(openAiMaxTokens(p))
                        .returnThinking(true)
                        .httpClientBuilder(new StopCapableHttpClientBuilder(llmCancellation))
                        .timeout(DEFAULT_TIMEOUT)
                        .listeners(listeners);
                if (hasText(p.getBaseUrl())) {
                    builder.baseUrl(p.getBaseUrl());
                }
                applySampling(builder);
                yield builder.build();
            }
            case ModelProfile.PROTOCOL_ANTHROPIC -> {
                var builder = AnthropicChatModel.builder()
                        .apiKey(p.getApiKey())
                        .modelName(p.getModel())
                        .temperature(temperature)
                        .maxTokens(p.getMaxTokens() != null ? p.getMaxTokens() : ANTHROPIC_DEFAULT_MAX_TOKENS)
                        .returnThinking(true)
                        .httpClientBuilder(new StopCapableHttpClientBuilder(llmCancellation))
                        .timeout(DEFAULT_TIMEOUT)
                        .listeners(listeners);
                if (hasText(p.getBaseUrl())) {
                    builder.baseUrl(p.getBaseUrl());
                }
                yield builder.build();
            }
            case ModelProfile.PROTOCOL_HQAI -> hqaiChatModel(p, temperature, DEFAULT_TIMEOUT,
                    listeners, null);
            case ModelProfile.PROTOCOL_DEMO -> aiConfig.demoChatModel();
            default -> throw new IllegalArgumentException("未知协议: " + p.getProtocol());
        }, p);
    }

    /**
     * 按档案构建同步模型，可指定推理强度（仅 OpenAI 兼容协议生效）。
     *
     * <p>用于意图分类器这类「无工具单轮小请求」：沿用主模型档案，但关掉/压低思考——
     * 实测 3425 网关 group/never-stuck，同一 prompt：unset 105 reasoning_tokens、
     * none 57、low 6、minimal 22、medium 114（medium 比不设更费）。分类只需输出一个
     * 意图标签，不需要思考链。
     *
     * <p>注意：模型层默认值会被请求级 {@code withReasoningEffort} 的 overrideWith 覆盖，
     * 故只适用于不走请求级注入的独立模型（分类器/润色器/主题提炼器）。
     */
    public ChatModel chatModelOf(ModelProfile p, String reasoningEffort) {
        double temperature = aiConfig.temperatureOf("chat");
        return heal( switch (protocolOf(p)) {
            case ModelProfile.PROTOCOL_OPENAI -> {
                var builder = OpenAiChatModel.builder()
                        .apiKey(p.getApiKey())
                        .modelName(p.getModel())
                        .temperature(temperature)
                        // 输出上限必须携带：不传则上游给多大烧多大，复读损失无界（档案配置优先）
                        .maxTokens(openAiMaxTokens(p))
                        // 上游 reasoning 内容映射进 AiMessage.thinking（默认 false 时被静默丢弃）
                        .returnThinking(true)
                        // 真停止：HttpClient 层截获 SSE 取消句柄（同步路径仅消费武装标记防串流）
                        .httpClientBuilder(new StopCapableHttpClientBuilder(llmCancellation))
                        .timeout(DEFAULT_TIMEOUT)
                        .listeners(callLogListeners(p));
                if (hasText(p.getBaseUrl())) {
                    builder.baseUrl(p.getBaseUrl());
                }
                if (hasText(reasoningEffort)) {
                    builder.reasoningEffort(reasoningEffort);
                }
                applySampling(builder);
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
            case ModelProfile.PROTOCOL_HQAI -> hqaiChatModel(p, temperature, DEFAULT_TIMEOUT,
                    callLogListeners(p), reasoningEffort);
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
                        // 输出上限必须携带：不传则上游给多大烧多大，复读损失无界（档案配置优先）
                        .maxTokens(openAiMaxTokens(p))
                        // 上游 reasoning 增量映射到 onPartialThinking（默认 false 时不回调，思考流被静默丢弃）
                        .returnThinking(true)
                        // 真停止：SSE parsingHandle 按会话登记，cancelStream 物理掐断在途生成
                        .httpClientBuilder(new StopCapableHttpClientBuilder(llmCancellation))
                        .timeout(DEFAULT_TIMEOUT)
                        .listeners(callLogListeners(p))
                        // OpenAI 流式默认不回 usage，显式请求回传 token 用量（否则统计 token 全 NULL）
                        .customParameters(Map.of("stream_options", Map.of("include_usage", true)));
                if (hasText(p.getBaseUrl())) {
                    builder.baseUrl(p.getBaseUrl());
                }
                applySampling(builder);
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
     * 上下文超限的兜底由记忆层负责（provider 400 → markContextOverflow 强制折叠 → 重发），
     * 装饰器层不做本地估算裁剪——token ≠ 字符，盲裁比撞 400 更危险。
     */
    private static ChatModel heal(ChatModel raw, ModelProfile p) {
        return ModelProfile.PROTOCOL_DEMO.equals(protocolOf(p)) ? raw : new SelfHealingChatModel(raw);
    }

    private StreamingChatModel heal(StreamingChatModel raw, ModelProfile p) {
        return ModelProfile.PROTOCOL_DEMO.equals(protocolOf(p)) ? raw
                : new SelfHealingStreamingChatModel(raw, llmCancellation, llmTransientRetry);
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
                        .maxTokens(64)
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

    /** OpenAI 兼容协议输出上限：档案显式配置优先，缺省 32768——复读烧满即停，损失有界（pi 同款结构保护）。 */
    private static int openAiMaxTokens(ModelProfile p) {
        return p.getMaxTokens() != null ? p.getMaxTokens() : OPENAI_DEFAULT_MAX_TOKENS;
    }

    /**
     * 采样惩罚透传（frequency/presence，db 可配；null = 不设置不透传）：OpenAI 协议兼容接口
     * 有效（anthropic 协议无对应参数）。生成层预防复读——重复 token 被惩罚，与输出上限
     * 的「损失有界」互补（pi 同款采样层预防，agentscope 暴露同款参数）。
     */
    private OpenAiChatModel.OpenAiChatModelBuilder applySampling(OpenAiChatModel.OpenAiChatModelBuilder builder) {
        Double freq = aiConfig.frequencyPenaltyOrNull();
        if (freq != null) {
            builder.frequencyPenalty(freq);
        }
        Double pres = aiConfig.presencePenaltyOrNull();
        if (pres != null) {
            builder.presencePenalty(pres);
        }
        return builder;
    }

    private OpenAiStreamingChatModel.OpenAiStreamingChatModelBuilder applySampling(
            OpenAiStreamingChatModel.OpenAiStreamingChatModelBuilder builder) {
        Double freq = aiConfig.frequencyPenaltyOrNull();
        if (freq != null) {
            builder.frequencyPenalty(freq);
        }
        Double pres = aiConfig.presencePenaltyOrNull();
        if (pres != null) {
            builder.presencePenalty(pres);
        }
        return builder;
    }

    /**
     * 大模型调用日志监听器（{@code himate.llm.call-log}，默认开）：正式模型每次请求一行流水
     * （档案/协议/模型/耗时/token），并同步落库用量统计表（{@code LlmUsageStatsStore}）。
     * 关闭时返回空表不挂载。demo 预构建实例与连通性测试模型不挂（短调直出，保持原样）。
     *
     * <p>同时挂真实用量锚点监听器（{@link UsageAnchorListener}）：压缩/降级水位只吃模型返回
     * 的真实 token，同步链路经 CURRENT_SESSION_ID 路由（流式回调线程不可见则跳过）。
     */
    private List<ChatModelListener> callLogListeners(ModelProfile p) {
        java.util.List<ChatModelListener> listeners = new java.util.ArrayList<>(2);
        if (llmCallLog) {
            listeners.add(new LlmCallLogListener(p.getId(), protocolOf(p), p.getProviderName(),
                    Boolean.TRUE.equals(p.getReasoning()), usageStatsStore));
        }
        listeners.add(new UsageAnchorListener(usageAnchorRouter()));
        return List.copyOf(listeners);
    }

    /** 锚点路由：懒取 AssistantRegistry（避免构造期循环依赖），不可用即丢弃。 */
    private top.dddpeter.himate.llm.UsageAnchorListener.AnchorRouter usageAnchorRouter() {
        return (sessionId, pressure, display) -> {
            AssistantRegistry registry = assistantRegistryProvider.getIfAvailable();
            if (registry != null) {
                registry.updateRealUsage(sessionId, pressure, display);
            }
        };
    }

    private ChatModel hqaiChatModel(ModelProfile p, double temperature, Duration timeout,
                                    List<ChatModelListener> listeners) {
        return hqaiChatModel(p, temperature, timeout, listeners, null);
    }

    /** HQAI 档案同步模型，可指定推理强度（分类器等无工具单轮小请求用）。 */
    private ChatModel hqaiChatModel(ModelProfile p, double temperature, Duration timeout,
                                    List<ChatModelListener> listeners, String reasoningEffort) {
        String[] creds = hqaiCredentialsOf(p);
        var builder = OpenAiChatModel.builder()
                .httpClientBuilder(new StopCapableHttpClientBuilder(llmCancellation,
                        new HqaiHttpClientBuilder(hqaiBaseUrl, creds[0], creds[1])))
                .apiKey("hqai")          // 占位：LangChain4j 要求非 null，真实鉴权由 HqaiHttpClient 注入
                .modelName(hasText(p.getModel()) ? p.getModel() : "kimi-k2.6")
                .temperature(temperature)
                .maxTokens(openAiMaxTokens(p))   // 同 openai 协议：输出上限必须携带
                .returnThinking(true)    // 同 openai 协议：reasoning 映射进 AiMessage.thinking
                .timeout(timeout)
                .listeners(listeners);
        if (hasText(reasoningEffort)) {
            builder.reasoningEffort(reasoningEffort);
        }
        applySampling(builder);
        return builder.build();
    }

    private StreamingChatModel hqaiStreamingChatModel(ModelProfile p, double temperature, Duration timeout,
                                                      List<ChatModelListener> listeners) {
        String[] creds = hqaiCredentialsOf(p);
        var builder = OpenAiStreamingChatModel.builder()
                // 真停止：SSE parsingHandle 按会话登记（HQAI 传输层同样走标准 parser/context 协议）
                .httpClientBuilder(new StopCapableHttpClientBuilder(llmCancellation,
                        new HqaiHttpClientBuilder(hqaiBaseUrl, creds[0], creds[1])))
                .apiKey("hqai")
                .modelName(hasText(p.getModel()) ? p.getModel() : "kimi-k2.6")
                .temperature(temperature)
                .maxTokens(openAiMaxTokens(p))   // 同 openai 协议：输出上限必须携带
                .returnThinking(true)    // 同 openai 协议：reasoning 增量映射到 onPartialThinking
                .timeout(timeout)
                .listeners(listeners);
        applySampling(builder);
        return builder.build();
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
