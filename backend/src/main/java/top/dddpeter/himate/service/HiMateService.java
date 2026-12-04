package top.dddpeter.himate.service;

import top.dddpeter.himate.media.MediaResult;
import com.alibaba.fastjson2.JSONObject;
import top.dddpeter.himate.model.ChatRequest;
import top.dddpeter.himate.model.ChatResponse;
import top.dddpeter.himate.model.Intent;
import top.dddpeter.himate.model.SseEvent;
import top.dddpeter.himate.skills.SkillRegistry;
import top.dddpeter.himate.skills.SkillTools;
import top.dddpeter.himate.tools.DocumentTools;
import top.dddpeter.himate.tools.MediaTools;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.mcp.McpToolProvider;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.web.search.WebSearchTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * HiMate 核心编排服务。
 *
 * <p>职责：
 * <ol>
 *   <li>意图识别（规则匹配，不消耗 LLM token）</li>
 *   <li>按意图路由到对应 AiService / 工具</li>
 *   <li>提供同步 {@link #chat} 与流式 {@link #chatStream}</li>
 * </ol>
 */
@Service
public class HiMateService {

    private static final Logger log = LoggerFactory.getLogger(HiMateService.class);

    private final dev.langchain4j.model.chat.ChatModel chatModel;
    private final StreamingChatModel streamingChatModel;
    private final McpToolProvider mcpToolProvider;
    private final DocumentTools documentTools;
    private final MediaTools mediaTools;
    /** SearXNG 搜索工具（可选，未启用时为 null）。 */
    private final WebSearchTool webSearchTool;
    /** OpenViking 共享记忆工具（可选，openviking.enabled=false 时为 null）。 */
    private final top.dddpeter.himate.memory.MemoryTools memoryTools;
    /** 技能注册表（目录为空时清单为空，注入自动降级为无技能）。 */
    private final SkillRegistry skillRegistry;
    /** 技能加载工具（有技能时注册到聊天/调研链路）。 */
    private final SkillTools skillTools;
    /** 会话展示消息的服务端副本（跨浏览器同步）。 */
    private final top.dddpeter.himate.memory.SessionMessageStore sessionMessageStore;
    /** 会话元数据 + 键值配置（SQLite）。 */
    private final top.dddpeter.himate.db.SessionMetaStore sessionMetaStore;
    /** 会话记忆文件持久化。 */
    private final top.dddpeter.himate.memory.FileChatMemoryStore fileChatMemoryStore;
    /** 本机用户记忆文件（~/.himate/USER.md 与 MEMORY.md）。 */
    private final top.dddpeter.himate.memory.UserMemoryStore userMemoryStore;
    /** 本机用户记忆工具（保存画像/追加记忆/精简合并）。 */
    private final top.dddpeter.himate.memory.UserMemoryTools userMemoryTools;
    /**
     * 公共 demo 端点（langchain4j.dev）的流式响应不支持中文（返回 '?'）。
     * 为 true 时，流式接口降级为「同步调用 + 分句推送」，保证 demo 场景中文正常。
     * 接入真实 LLM 后置 false 即恢复真正的 token 流式。
     */
    private final boolean syncStreamFallback;

    /** 每个会话独立的聊天记忆窗口（简化实现，未持久化）。 */
    private final ConcurrentHashMap<String, MessageWindowChatMemory> memoryStore = new ConcurrentHashMap<>();
    /** 当前请求会话 ID 的线程绑定（供工具层读取，如搜索预算守卫）。 */
    private static final ThreadLocal<String> CURRENT_SESSION_ID = new ThreadLocal<>();
    /** 缓存已构建的同步 AiService 实例（按用途区分），避免每次请求重建。 */
    private volatile HiMateAssistant cachedChatAssistant;
    private volatile HiMateAssistant cachedResearchAssistant;
    /** 缓存流式 AiService 实例（评审优化：原每请求重建）。 */
    private volatile StreamingAssistant cachedStreamChatAssistant;
    private volatile StreamingAssistant cachedStreamResearchAssistant;
    /** 清理过期 memory 的调度器。 */
    private final ScheduledExecutorService cleanupScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "memory-cleanup");
        t.setDaemon(true);
        return t;
    });
    /** memory 最大存活时间（分钟）。 */
    private static final long MEMORY_TTL_MINUTES = 30;
    /** 研究链路每会话搜索调用硬预算（application.yml 可覆盖）。 */
    private final int researchMaxSearches;
    /** memory 最后访问时间戳。 */
    private final ConcurrentHashMap<String, Long> memoryLastAccess = new ConcurrentHashMap<>();
    /** 温度分档配置读取（AiConfig.temperatureOf）。 */
    private final top.dddpeter.himate.config.AiConfig aiConfig;

    public HiMateService(dev.langchain4j.model.chat.ChatModel chatModel,
                                  StreamingChatModel streamingChatModel,
                                  McpToolProvider mcpToolProvider,
                                  DocumentTools documentTools,
                                  MediaTools mediaTools,
                                  ObjectProvider<WebSearchTool> webSearchToolProvider,
                                  ObjectProvider<top.dddpeter.himate.memory.MemoryTools> memoryToolsProvider,
                                  top.dddpeter.himate.memory.FileChatMemoryStore fileChatMemoryStore,
                                  top.dddpeter.himate.config.AiConfig aiConfig,
                                  top.dddpeter.himate.memory.UserMemoryStore userMemoryStore,
                                  top.dddpeter.himate.memory.UserMemoryTools userMemoryTools,
                                  SkillRegistry skillRegistry,
                                  SkillTools skillTools,
                                  top.dddpeter.himate.memory.SessionMessageStore sessionMessageStore,
                                  top.dddpeter.himate.db.SessionMetaStore sessionMetaStore,
                                  org.springframework.core.env.Environment env) {
        this.chatModel = chatModel;
        this.streamingChatModel = streamingChatModel;
        this.mcpToolProvider = mcpToolProvider;
        this.documentTools = documentTools;
        this.mediaTools = mediaTools;
        this.aiConfig = aiConfig;
        this.webSearchTool = webSearchToolProvider.getIfAvailable();
        this.memoryTools = memoryToolsProvider.getIfAvailable();
        this.fileChatMemoryStore = fileChatMemoryStore;
        this.userMemoryStore = userMemoryStore;
        this.userMemoryTools = userMemoryTools;
        this.skillRegistry = skillRegistry;
        this.skillTools = skillTools;
        this.sessionMessageStore = sessionMessageStore;
        this.sessionMetaStore = sessionMetaStore;
        this.researchMaxSearches = env.getProperty("agent.research.max-searches", Integer.class, 8);
        // 配置了 HQAI 凭证 → 真实流式（透穿接口原生支持中文）；否则 demo 端点需降级
        String keyId = env.getProperty("hqai.key-id", "");
        this.syncStreamFallback = keyId == null || keyId.isBlank();
        if (this.syncStreamFallback) {
            log.warn("未配置 HQAI 凭证，流式接口将降级为同步调用+分句推送（demo 端点不支持流式中文）");
        } else {
            log.info("已配置 HQAI 凭证，使用真实流式接口（透穿接口）");
        }
        log.info("WebSearchTool (SearXNG): {}", webSearchTool != null ? "已启用" : "未启用");
        log.info("MemoryTools (OpenViking): {}", memoryTools != null ? "已启用" : "未启用");

        // 定期清理过期的 memory（每 10 分钟执行一次）
        cleanupScheduler.scheduleAtFixedRate(this::cleanupExpiredMemory, 10, 10, TimeUnit.MINUTES);
    }

    /** 清理超过 TTL 未访问的会话 memory，防止内存泄漏。 */
    private void cleanupExpiredMemory() {
        long now = System.currentTimeMillis();
        long ttlMs = MEMORY_TTL_MINUTES * 60 * 1000;
        int removed = 0;
        var it = memoryLastAccess.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            if (now - entry.getValue() > ttlMs) {
                memoryStore.remove(entry.getKey());
                it.remove();
                removed++;
            }
        }
        if (removed > 0) {
            log.info("清理过期 memory: {} 个（剩余 {}）", removed, memoryStore.size());
        }
    }

    @jakarta.annotation.PreDestroy
    public void shutdown() {
        cleanupScheduler.shutdownNow();
    }

    // ======================== 同步聊天 ========================

    /** 会话级互斥锁：同一会话同时只处理一个请求，防止并发写坏记忆与状态（第十五章 15.4.2）。
     *  用 AtomicBoolean 而非 ReentrantLock：流式链路的锁要在 TokenStream 回调线程（非持锁线程）上释放。 */
    private final ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicBoolean> sessionLocks = new ConcurrentHashMap<>();

    /** 会话流广播器：sessionId → 正在运行的流（多窗口同会话观看）。 */
    private final ConcurrentHashMap<String, StreamHub> streamHubs = new ConcurrentHashMap<>();

    /** 尝试获取会话锁；失败返回 false（会话正忙）。 */
    private boolean tryLockSession(String sessionId) {
        java.util.concurrent.atomic.AtomicBoolean lock =
                sessionLocks.computeIfAbsent(sessionId, k -> new java.util.concurrent.atomic.AtomicBoolean(false));
        return lock.compareAndSet(false, true);
    }

    /** 释放会话锁（任意线程可调用）。 */
    private void unlockSession(String sessionId) {
        java.util.concurrent.atomic.AtomicBoolean lock = sessionLocks.get(sessionId);
        if (lock != null) {
            lock.set(false);
        }
    }

    public ChatResponse chat(ChatRequest request) {
        String sessionId = ensureSession(request.getSessionId());
        request.setSessionId(sessionId);
        CURRENT_SESSION_ID.set(sessionId);
        if (!tryLockSession(sessionId)) {
            CURRENT_SESSION_ID.remove();
            return ChatResponse.error("该会话正在处理上一个请求，请稍候再发送。", sessionId);
        }
        try {
            Intent intent = classifyIntent(request);
            return switch (intent) {
                case FILE_QA -> handleFileQa(request, sessionId);
                case RESEARCH -> handleResearch(request, sessionId);
                case MEDIA_GENERATION -> handleMedia(request, sessionId);
                case SIMPLE_CHAT -> handleSimpleChat(request, sessionId);
            };
        } finally {
            unlockSession(sessionId);
            CURRENT_SESSION_ID.remove();
        }
    }

    private ChatResponse handleSimpleChat(ChatRequest request, String sessionId) {
        HiMateAssistant assistant = getChatAssistant();
        String answer;
        try {
            answer = assistant.chat(request.getMessage(), sessionId);
        } catch (RuntimeException e) {
            log.warn("普通对话失败: {}", e.getMessage());
            return ChatResponse.error("对话服务暂时不可用：" + e.getMessage(), sessionId);
        }
        return ChatResponse.text(answer, sessionId);
    }

    /** 懒加载并缓存通用聊天 AiService（线程安全）。 */
    private HiMateAssistant getChatAssistant() {
        if (cachedChatAssistant == null) {
            synchronized (this) {
                if (cachedChatAssistant == null) {
                    var builder = AiServices.builder(HiMateAssistant.class)
                            .chatModel(chatModel)
                            .chatMemoryProvider(id -> memoryFor(id.toString()))
                            .chatRequestTransformer(composeTransformers(skillAppendingTransformer(),
                                    userMemoryAppendingTransformer()));
                    registerMemoryTools(builder);
                    registerSkillTools(builder);
                    registerUserMemoryTools(builder);
                    cachedChatAssistant = builder.build();
                }
            }
        }
        return cachedChatAssistant;
    }

    /** 懒加载并缓存调研 AiService（带 MCP + SearXNG + 记忆工具，搜索调用有会话级硬预算）。 */
    private HiMateAssistant getResearchAssistant() {
        if (cachedResearchAssistant == null) {
            synchronized (this) {
                if (cachedResearchAssistant == null) {
                    var builder = AiServices.builder(HiMateAssistant.class)
                            .chatModel(chatModel)
                            .chatMemoryProvider(id -> memoryFor(id.toString()))
                            .toolProvider(mcpToolProvider)
                            .maxToolCallingRoundTrips(12)
                            // 修复：chatModel 只带 chat 档温度（0.5），research 需 0.2，按方法名覆盖
                            .chatRequestTransformer(composeTransformers(temperatureTransformer("research"),
                                    composeTransformers(skillAppendingTransformer(), userMemoryAppendingTransformer())));
                    registerSearchToolWithBudget(builder);
                    registerMemoryTools(builder);
                    registerSkillTools(builder);
                    registerUserMemoryTools(builder);
                    cachedResearchAssistant = builder.build();
                }
            }
        }
        return cachedResearchAssistant;
    }

    /**
     * 按链路温度覆盖请求参数的 transformer。
     *
     * <p>chatModel Bean 的温度是 chat 档（AiConfig 只能建一个模型实例），
     * research/docqa/classify 链路必须用各自档位，否则温度分档配置形同虚设。
     * 通过 AiServices 的 chatRequestTransformer 在每次调用前改写 ChatRequest.parameters，
     * 比新建多个 ChatModel Bean 更轻。
     */
    private java.util.function.UnaryOperator<dev.langchain4j.model.chat.request.ChatRequest> temperatureTransformer(String profile) {
        double temp = aiConfig.temperatureOf(profile);
        return request -> {
            var params = dev.langchain4j.model.openai.OpenAiChatRequestParameters.builder()
                    .overrideWith(request.parameters())
                    .temperature(temp)
                    .build();
            return dev.langchain4j.model.chat.request.ChatRequest.builder()
                    .messages(request.messages())
                    .parameters(params)
                    .build();
        };
    }

    /**
     * 注册搜索工具（显式参数名门面 + 会话级预算守卫）。
     *
     * <p>不用 {@code tools(webSearchTool)} 直接注册：langchain4j-core 1.18 的
     * {@code WebSearchTool.searchWeb} 参数名反射回退为 {@code arg0}，deepseek-flash
     * 实测传参对不上（{@code searchTerms cannot be null or blank}）。
     * {@link top.dddpeter.himate.tools.GuardedSearchTool} 用 {@code @P(name="query")}
     * 显式命名，并用 ThreadLocal 把当前会话 ID 传给预算守卫。
     */
    private void registerSearchToolWithBudget(AiServices<?> builder) {
        if (webSearchTool == null) {
            return;
        }
        var guarded = new top.dddpeter.himate.tools.GuardedSearchTool(
                webSearchTool, researchMaxSearches, CURRENT_SESSION_ID::get);
        this.searchBudgetGuard = guarded;
        builder.tools(guarded);
        log.debug("已注册 GuardedSearchTool + 预算守卫 max={}", researchMaxSearches);
    }

    /** 缓存文档问答 assistant（修复：原每请求重建）。 */
    private volatile HiMateAssistant cachedDocQaAssistant;

    private ChatResponse handleFileQa(ChatRequest request, String sessionId) {
        String text;
        try {
            text = documentTools.parseDocument(request.getFilePath(), request.getFileType());
        } catch (Exception e) {
            return ChatResponse.text("文件解析失败: " + e.getMessage(), sessionId);
        }
        // 文件问答也接入会话记忆，支持多轮追问（缓存实例）
        if (cachedDocQaAssistant == null) {
            synchronized (this) {
                if (cachedDocQaAssistant == null) {
                    cachedDocQaAssistant = AiServices.builder(HiMateAssistant.class)
                            .chatModel(chatModel)
                            .chatMemoryProvider(id -> memoryFor(id.toString()))
                            // 修复：docqa 链路温度应为 0.2 档（chatModel Bean 自带 0.5）
                            .chatRequestTransformer(temperatureTransformer("docqa"))
                            .build();
                }
            }
        }
        String answer;
        try {
            answer = cachedDocQaAssistant.answerAboutDocument(text, request.getMessage());
        } catch (RuntimeException e) {
            log.warn("文档问答失败: {}", e.getMessage());
            return ChatResponse.error("文档问答失败：" + e.getMessage(), sessionId);
        }
        return ChatResponse.text(answer, sessionId);
    }

    private ChatResponse handleResearch(ChatRequest request, String sessionId) {
        try {
            String report = getResearchAssistant().research(request.getMessage(), sessionId);
            return ChatResponse.text(report, sessionId);
        } catch (RuntimeException e) {
            // 工具调用轮次超限等异常：显式返回错误而非 500 堆栈
            log.warn("调研失败: {}", e.getMessage());
            return ChatResponse.error("调研过程中断：" + e.getMessage() + "。请缩小问题范围后重试。", sessionId);
        }
    }

    /** 懒加载并缓存流式简单聊天 AiService（FILE_QA 复用同一实例）。 */
    private StreamingAssistant getStreamChatAssistant() {
        if (cachedStreamChatAssistant == null) {
            synchronized (this) {
                if (cachedStreamChatAssistant == null) {
                    var builder = AiServices.builder(StreamingAssistant.class)
                            .streamingChatModel(streamingChatModel)
                            .chatMemoryProvider(id -> memoryFor(id.toString()))
                            .chatRequestTransformer(composeTransformers(skillAppendingTransformer(),
                                    userMemoryAppendingTransformer()));
                    registerMemoryTools(builder);
                    registerSkillTools(builder);
                    registerUserMemoryTools(builder);
                    cachedStreamChatAssistant = builder.build();
                }
            }
        }
        return cachedStreamChatAssistant;
    }

    /**
     * 若 SearXNG 搜索工具已启用，注册到 AiService builder。
     * {@link WebSearchTool#searchWeb} 带 {@code @Tool} 注解，可通过 {@code tools()} 注册。
     */
    private void registerSearchTool(AiServices<?> builder) {
        if (webSearchTool != null) {
            builder.tools(webSearchTool);
            log.debug("已注册 WebSearchTool (SearXNG)");
        }
    }

    /** 若 OpenViking 共享记忆工具已启用，注册到 AiService builder。 */
    private void registerMemoryTools(AiServices<?> builder) {
        if (memoryTools != null) {
            builder.tools(memoryTools);
            log.debug("已注册 MemoryTools (OpenViking)");
        }
    }

    /** 若有可用技能，注册 loadSkill 工具到 AiService builder。 */
    private void registerSkillTools(AiServices<?> builder) {
        if (!skillRegistry.list().isEmpty()) {
            builder.tools(skillTools);
            log.debug("已注册 SkillTools（技能数 {}）", skillRegistry.list().size());
        }
    }

    /** 注册本机用户记忆工具（保存画像/追加记忆/精简合并）。 */
    private void registerUserMemoryTools(AiServices<?> builder) {
        builder.tools(userMemoryTools);
        log.debug("已注册 UserMemoryTools");
    }

    /** 顺序组合两个请求 transformer（先温度、后技能追加）。 */
    private static java.util.function.UnaryOperator<dev.langchain4j.model.chat.request.ChatRequest> composeTransformers(
            java.util.function.UnaryOperator<dev.langchain4j.model.chat.request.ChatRequest> first,
            java.util.function.UnaryOperator<dev.langchain4j.model.chat.request.ChatRequest> second) {
        return request -> second.apply(first.apply(request));
    }

    /** 注入 prompt 的 USER.md 字符上限（用户画像应短小）。 */
    private static final int USER_INJECT_CHARS = 4000;
    /** 注入 prompt 的 MEMORY.md 字符上限（超出截断，防止占满上下文窗口）。 */
    private static final int MEMORY_INJECT_CHARS = 8000;

    /**
     * 生成把用户记忆段落追加到 system message 的 transformer。
     *
     * <p>段落内容每次请求即时读取：画像/记忆文件可能在会话中途由工具首次创建，
     * 不能在构建 assistant 时快照。已有文件注入内容；缺失文件注入访谈指令（引导模型
     * 简短提问后调用 saveUserProfile/saveMemory 创建）。
     */
    private java.util.function.UnaryOperator<dev.langchain4j.model.chat.request.ChatRequest> userMemoryAppendingTransformer() {
        return request -> appendSystemSection(request, userMemorySection());
    }

    /** 组装用户记忆段落：文件齐全 → 注入内容；有缺失 → 注入对应的初始化访谈指令。 */
    private String userMemorySection() {
        boolean hasUser = userMemoryStore.userExists();
        boolean hasMemory = userMemoryStore.memoryExists();
        log.info("userMemorySection: hasUser={} hasMemory={}", hasUser, hasMemory);
        if (hasUser && hasMemory) {
            String memory = truncate(userMemoryStore.readMemory(), MEMORY_INJECT_CHARS);
            return """
                    【用户记忆】
                    以下是本机用户的画像与长期记忆，回答时主动运用，无需复述：
                    --- USER.md ---
                    %s
                    --- MEMORY.md ---
                    %s
                    对话中获得具备长期价值的新事实（用户偏好、环境、决策）时调用 saveMemory 追加；
                    记忆条目重复或过时时调用 rewriteMemory 合并精简。"""
                    .formatted(truncate(userMemoryStore.readUser(), USER_INJECT_CHARS), memory);
        }
        StringBuilder sb = new StringBuilder("【用户资料初始化（当前最高优先级）】\n本机用户目录（~/.himate/）");
        if (!hasUser) {
            sb.append("尚无 USER.md（用户画像：称呼、职业/角色、交互偏好）");
        }
        if (!hasUser && !hasMemory) {
            sb.append("，也");
        }
        if (!hasMemory) {
            sb.append("尚无 MEMORY.md（跨会话长期记忆）");
        }
        sb.append("。建立用户档案是本轮对话的首要任务：\n");
        sb.append("请在本次回复的开头，用一两个简短问题向用户了解缺失的信息；拿到明确信息后立即调用 saveUserProfile（写 USER.md）与 saveMemory（写 MEMORY.md）创建缺失的文件，创建完成后不要再重复询问。\n");
        sb.append("用户不愿提供时如实跳过并正常对话，不要纠缠，也不要编造。");
        return sb.toString();
    }

    private static String truncate(String s, int maxChars) {
        return s.length() <= maxChars ? s : s.substring(0, maxChars) + "\n…（过长已截断）";
    }

    /**
     * 生成把技能清单追加到 system message 的 transformer。
     *
     * <p>chatRequestTransformer 在 prompt 模板渲染后执行，对 @SystemMessage 注解（含 FILE_QA
     * 文档模板）统一追加技能段落；无技能时返回 identity，不产生额外开销。
     */
    private java.util.function.UnaryOperator<dev.langchain4j.model.chat.request.ChatRequest> skillAppendingTransformer() {
        String section = skillRegistry.promptSection();
        if (section.isEmpty()) {
            return java.util.function.UnaryOperator.identity();
        }
        return request -> appendSystemSection(request, section);
    }

    /** 把段落追加到请求的第一个 system message；无 system message 时置于消息列表首位。 */
    private static dev.langchain4j.model.chat.request.ChatRequest appendSystemSection(
            dev.langchain4j.model.chat.request.ChatRequest request, String section) {
        java.util.List<ChatMessage> updated = new ArrayList<>(request.messages().size() + 1);
        boolean appended = false;
        for (ChatMessage message : request.messages()) {
            if (!appended && message instanceof SystemMessage sm) {
                updated.add(SystemMessage.from(sm.text() + "\n\n" + section));
                appended = true;
            } else {
                updated.add(message);
            }
        }
        if (!appended) {
            updated.add(0, SystemMessage.from(section));
        }
        return dev.langchain4j.model.chat.request.ChatRequest.builder()
                .messages(updated)
                .parameters(request.parameters())
                .build();
    }

    private ChatResponse handleMedia(ChatRequest request, String sessionId) {
        String msg = request.getMessage();
        String desc = msg == null ? "" : msg;
        if (containsAny(msg, IMAGE_KEYS) || imageSticky.containsKey(sessionId)
                || pendingImagePrompts.containsKey(sessionId)) {
            // 修复：进入图片分支前先清理过期的粘滞上下文（原 containsKey 命中过期条目后
            // 走"粘滞拼接"分支，把新描述拼到 5 分钟前的旧 prompt 上，生成错误图片）
            ImageSticky sticky = imageSticky.get(sessionId);
            if (sticky != null && System.currentTimeMillis() - sticky.at() > IMAGE_STICKY_MS) {
                imageSticky.remove(sessionId);
                sticky = null;
            }
            // 优先级：LLM 融合描述 > 粘滞拼接 > 原始消息
            String pending = pendingImagePrompts.remove(sessionId);
            String fullDesc = pending != null ? pending
                    : (sticky != null && !containsAny(msg, IMAGE_KEYS)
                            ? sticky.prompt() + "，" + desc : desc);
            if (desc.isBlank() && fullDesc.isBlank()) {
                return ChatResponse.text("请描述你想生成的图片内容。", sessionId);
            }
            MediaResult r = mediaTools.generateImageFile(fullDesc, "realistic", MediaTools.resolveSize(fullDesc));
            log.info("[trace] media=image sessionId={} descLen={} success={} providerErr={}",
                    sessionId, fullDesc.length(), r.success(), r.errorMessage());
            if (r.success()) {
                imageSticky.put(sessionId, new ImageSticky(fullDesc, System.currentTimeMillis()));
            }
            return mediaResponse(sessionId, r, "已为你生成图片", "图片生成失败");
        }
        if (containsAny(msg, SPEECH_KEYS)) {
            return mediaResponse(sessionId, mediaTools.generateSpeechFile(desc, "female"), "已为你生成语音", "语音生成失败");
        }
        if (containsAny(msg, PPT_KEYS)) {
            return mediaResponse(sessionId, mediaTools.generatePptFile(desc), "已为你生成 PPT", "PPT 生成失败");
        }
        return ChatResponse.text("请明确你要生成的媒体类型：图片、语音或 PPT。", sessionId);
    }

    /** 统一媒体结果组装：成功带 fileUrl+mediaType，失败降级为可读文案。 */
    private static ChatResponse mediaResponse(String sessionId, MediaResult r, String okText, String failHint) {
        if (r.success() && r.location() != null) {
            return ChatResponse.builder().type("media").content(okText)
                    .fileUrl(r.location()).mediaType(r.mediaType()).sessionId(sessionId).build();
        }
        String why = r.errorMessage() == null ? "" : (":" + r.errorMessage());
        return ChatResponse.text("【" + failHint + "】" + why, sessionId);
    }

    // ======================== 流式聊天 ========================

    public void chatStream(ChatRequest request, SseEmitter emitter) {
        String sessionId = ensureSession(request.getSessionId());
        request.setSessionId(sessionId);
        CURRENT_SESSION_ID.set(sessionId);
        if (!tryLockSession(sessionId)) {
            CURRENT_SESSION_ID.remove();
            // 同会话已有流在运行：不报错，把本窗口接入为观看者（多开窗口同步观看流式输出）
            StreamHub hub = streamHubs.get(sessionId);
            if (hub != null) {
                hub.join(emitter);
                return;
            }
            try {
                emitter.send(SseEvent.error("该会话正在处理上一个请求，请稍候再发送。", "SESSION_BUSY"));
                emitter.send(SseEvent.done(sessionId));
                emitter.complete();
            } catch (Exception ignored) {}
            return;
        }
        boolean lockDelegatedToStream = false;
        try {
            lockDelegatedToStream = doChatStream(request, emitter, sessionId);
        } finally {
            // 异步流式路径把锁移交给 TokenStream 回调释放（流结束才解锁，多窗口同会话在流式期间正确互斥）；
            // 同步完成的路径（媒体/文档/降级/异常）在此兜底释放。移交后重复释放是幂等的
            if (!lockDelegatedToStream) {
                unlockSession(sessionId);
                CURRENT_SESSION_ID.remove();
            }
        }
    }

    /** @return true=锁已移交流回调（流式路径），false=本次调用已同步完成，锁仍由当前线程持有 */
    private boolean doChatStream(ChatRequest request, SseEmitter emitter, String sessionId) {
        Intent intent = classifyIntent(request);

        try {
            if (intent == Intent.MEDIA_GENERATION) {
                // 媒体生成不走 LLM 流式，先推状态再执行，最后推 media 事件
                try {
                    emitter.send(SseEvent.text("正在生成，请稍候…"));
                } catch (Exception ignored) {}
                ChatResponse r = handleMedia(request, sessionId);
                emitter.send(SseEvent.text(r.getContent()));
                if (r.getFileUrl() != null) {
                    emitter.send(SseEvent.media(r.getMediaType(), r.getFileUrl()));
                }
                emitter.send(SseEvent.done(sessionId));
                emitter.complete();
                return false;
            }

            if (syncStreamFallback) {
                // demo 端点不支持流式中文 → 同步调用 + 分句推送
                streamSyncFallback(request, sessionId, intent, emitter);
                return false;
            } else if (intent == Intent.RESEARCH) {
                // 带工具的流式：LLM 可自主调用 MCP + SearXNG + 记忆工具（缓存实例）
                if (cachedStreamResearchAssistant == null) {
                    synchronized (this) {
                        if (cachedStreamResearchAssistant == null) {
                            var builder = AiServices.builder(StreamingAssistant.class)
                                    .streamingChatModel(streamingChatModel)
                                    .chatMemoryProvider(id -> memoryFor(id.toString()))
                                    .toolProvider(mcpToolProvider)
                                    .maxToolCallingRoundTrips(12)
                                    .chatRequestTransformer(composeTransformers(temperatureTransformer("research"),
                                            composeTransformers(skillAppendingTransformer(), userMemoryAppendingTransformer())));
                            registerSearchToolWithBudget(builder);
                            registerMemoryTools(builder);
                            registerSkillTools(builder);
                            registerUserMemoryTools(builder);
                            cachedStreamResearchAssistant = builder.build();
                        }
                    }
                }
                StreamHub hub = createHub(emitter, sessionId, request);
                streamToken(cachedStreamResearchAssistant.chat(request.getMessage(), sessionId), hub, sessionId);
                return true;
            } else if (intent == Intent.FILE_QA) {
                // 文档问答流式：解析文档文本注入模板，逐 token 推送（修复：原落入 SIMPLE_CHAT 分支未注入文档）
                String docText;
                try {
                    docText = documentTools.parseDocument(request.getFilePath(), request.getFileType());
                } catch (Exception e) {
                    log.warn("文档解析失败: {}", e.getMessage());
                    emitter.send(SseEvent.error("文件解析失败: " + e.getMessage(), "FILE_PARSE"));
                    emitter.send(SseEvent.done(sessionId));
                    emitter.complete();
                    return false;
                }
                StreamHub hub = createHub(emitter, sessionId, request);
                streamToken(getStreamChatAssistant().chatAboutDocument(docText, request.getMessage(), sessionId), hub, sessionId);
                return true;
            } else {
                // 简单聊天（缓存实例 + 记忆工具）
                StreamHub hub = createHub(emitter, sessionId, request);
                streamToken(getStreamChatAssistant().chat(request.getMessage(), sessionId), hub, sessionId);
                return true;
            }
        } catch (Exception e) {
            if (isClientDisconnect(e)) {
                log.debug("SSE 客户端断开: sessionId={}", sessionId);
            } else {
                log.error("流式处理失败", e);
            }
            try {
                String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                emitter.send(SseEvent.error(msg, "UPSTREAM_FAIL"));
            } catch (Exception ignored) {}
            emitter.completeWithError(e);
            return false;
        }
    }

    /**
     * demo 端点降级：用同步模型拿到完整中文回答后，按标点/换行切分成片段，
     * 逐段以 SSE text 事件推送，模拟流式打字效果。
     */
    private void streamSyncFallback(ChatRequest request, String sessionId, Intent intent, SseEmitter emitter)
            throws java.io.IOException, InterruptedException {
        String fullText;
        if (intent == Intent.FILE_QA) {
            ChatResponse r = handleFileQa(request, sessionId);
            fullText = r.getContent();
        } else {
            // SIMPLE_CHAT / RESEARCH 均用缓存的同步 assistant
            if (intent == Intent.RESEARCH) {
                fullText = getResearchAssistant().research(request.getMessage(), sessionId);
            } else {
                fullText = getChatAssistant().chat(request.getMessage(), sessionId);
            }
        }

        for (String chunk : splitForStreaming(fullText)) {
            emitter.send(SseEvent.text(chunk));
            Thread.sleep(40); // 轻微延迟，营造打字感
        }
        emitter.send(SseEvent.done(sessionId));
        emitter.complete();
    }

    /** 按句末标点/换行切成流式片段，保留分隔符。支持中英文标点。 */
    private static java.util.List<String> splitForStreaming(String text) {
        if (text == null || text.isEmpty()) return java.util.List.of();
        java.util.List<String> chunks = new java.util.ArrayList<>();
        // 覆盖中文（。！？）+ 英文（.!?:;）+ 换行
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "[^。！？!?.?:;\\n]+[。！？!?.?:;\\n]?").matcher(text);
        while (m.find()) {
            String g = m.group();
            if (!g.isBlank()) chunks.add(g);
        }
        return chunks;
    }

    /** 创建会话流广播器并登记（流结束后由 streamToken 回调移除）。 */
    private StreamHub createHub(SseEmitter emitter, String sessionId, ChatRequest request) {
        StreamHub hub = new StreamHub(emitter, request.getMessage(),
                request.getClientUserMessageId(), request.getClientAssistantId());
        streamHubs.put(sessionId, hub);
        return hub;
    }

    /** 当前正在流式输出的会话列表（跨浏览器"聊天中"动效与自动接入的数据源）。 */
    public java.util.List<Map<String, Object>> activeStreams() {
        return streamHubs.entrySet().stream()
                .map(e -> Map.<String, Object>of(
                        "sessionId", e.getKey(),
                        "startedAt", e.getValue().startedAt(),
                        "userMessage", e.getValue().userMessage()))
                .toList();
    }

    /** 观看窗口接入正在运行的会话流（多开窗口同步观看）。无进行中的流时推 done 收尾。 */
    public void joinStream(String sessionId, SseEmitter emitter) {
        StreamHub hub = streamHubs.get(sessionId);
        if (hub != null) {
            hub.join(emitter);
            return;
        }
        try {
            emitter.send(SseEvent.done(sessionId));
            emitter.complete();
        } catch (Exception ignored) {}
    }

    private void streamToken(dev.langchain4j.service.TokenStream stream, StreamHub hub, String sessionId) {
        // 流结束（完成或出错）时释放会话锁——锁在 chatStream 获取、经 doChatStream 移交到这里
        Runnable finishUp = () -> {
            hub.completeAll();
            streamHubs.remove(sessionId);
            unlockSession(sessionId);
            CURRENT_SESSION_ID.remove();
        };
        stream.onPartialResponse(token -> {
                    try {
                        hub.broadcastText(token);
                    } catch (Exception e) {
                        if (isClientDisconnect(e)) {
                            log.debug("SSE 客户端断开（token 推送阶段）");
                        } else {
                            log.warn("SSE 发送失败: {}", e.getMessage());
                        }
                    }
                })
                .beforeToolExecution(before -> {
                    // 工具调用开始
                    try {
                        dev.langchain4j.agent.tool.ToolExecutionRequest req = before.request();
                        String id = req.id() == null ? req.name() + "-" + System.nanoTime() : req.id();
                        hub.send(SseEvent.toolCall(id, req.name(), req.arguments()));
                    } catch (Exception ignored) {}
                })
                .onToolExecuted(toolExecution -> {
                    // 工具调用结束
                    try {
                        dev.langchain4j.agent.tool.ToolExecutionRequest req = toolExecution.request();
                        String id = req.id() == null ? req.name() : req.id();
                        hub.send(SseEvent.toolResult(id, req.name(), toolExecution.result()));
                    } catch (Exception ignored) {}
                })
                .onCompleteResponse(resp -> {
                    try {
                        hub.send(SseEvent.done(sessionId));
                    } catch (Exception ignored) {}
                    finishUp.run();
                })
                .onError(err -> {
                    try {
                        String msg = err.getMessage() == null
                                ? (err.getClass().getSimpleName() + "，请稍后重试")
                                : err.getMessage();
                        hub.send(SseEvent.error(msg));
                    } catch (Exception ignored) {}
                    finishUp.run();
                })
                .start();
    }

    // ======================== 意图识别（规则） ========================

    /** 调研意图关键词（命中走联网搜索链路）。 */
    private static final List<String> RESEARCH_KEYS = List.of(
            "调研", "研究", "分析", "research", "调查", "查一下", "帮我查");

    /** 图片生成意图关键词：覆盖口语化表达，避免单字"图"误伤（如"图神经网络"）。 */
    private static final List<String> IMAGE_KEYS = List.of(
            "生成图片", "生成图", "画图", "画一", "画个", "画张", "画只", "帮我画", "给我画",
            "来一张", "来张", "一张图", "配图", "插画", "海报", "头像", "壁纸", "绘制",
            "image", "draw", "paint");

    /** 语音合成意图关键词。 */
    private static final List<String> SPEECH_KEYS = List.of(
            "语音", "朗读", "tts", "转语音", "读出来", "念出来", "读一遍", "念一遍",
            "配音", "播报", "audio", "speech", "voice");

    /** PPT 生成意图关键词。 */
    private static final List<String> PPT_KEYS = List.of(
            "ppt", "演示文稿", "幻灯片", "做演示", "汇报材料", "slides", "deck", "powerpoint");

    /** 聊天强信号：短句含这些词/符号时即使是图片会话也不粘滞（防止误路由）。 */
    private static final List<String> CHAT_SIGNAL_KEYS = List.of(
            "？", "?", "吗", "呢", "什么是", "为什么", "怎么", "如何",
            "调研", "研究", "查一下", "讲", "说", "聊", "介绍", "推荐", "解释", "翻译", "写");

    /** 图片粘滞窗口：距上次成功生图不超过此时长，短句延续生图意图。 */
    private static final long IMAGE_STICKY_MS = 5 * 60 * 1000L;

    /** 会话粘滞上下文：最近一次成功生图的 prompt 与时间。 */
    private record ImageSticky(String prompt, long at) {}

    private final ConcurrentHashMap<String, ImageSticky> imageSticky = new ConcurrentHashMap<>();

    /** LLM 分类出的完整生图描述（sessionId → 融合上下文的 prompt），handleMedia 消费后移除。 */
    private final ConcurrentHashMap<String, String> pendingImagePrompts = new ConcurrentHashMap<>();

    private volatile IntentClassifier cachedClassifier;
    private final LlmOutputParser llmOutputParser = new LlmOutputParser();
    private final IntentTelemetry intentTelemetry = new IntentTelemetry();
    /** 预算守卫单例（同步/流式研究链路共用），deleteSession 时清理。 */
    private volatile top.dddpeter.himate.tools.GuardedSearchTool searchBudgetGuard;

    private IntentClassifier getClassifier() {
        if (cachedClassifier == null) {
            synchronized (this) {
                if (cachedClassifier == null) {
                    cachedClassifier = AiServices.builder(IntentClassifier.class)
                            .chatModel(chatModel)
                            .build();
                }
            }
        }
        return cachedClassifier;
    }

    private Intent classifyIntent(ChatRequest request) {
        if (request.getFilePath() != null && !request.getFilePath().isBlank()) {
            intentTelemetry.recordIntent("file_qa");
            log.info("[trace] intent=file_qa reason=带文件路径 sessionId={}", request.getSessionId());
            return Intent.FILE_QA;
        }
        String msg = request.getMessage() == null ? "" : request.getMessage();
        if (containsAny(msg, RESEARCH_KEYS)) {
            intentTelemetry.recordIntent("research(规则)");
            log.info("[trace] intent=research reason=规则关键词 sessionId={}", request.getSessionId());
            return Intent.RESEARCH;
        }
        if (containsAny(msg, IMAGE_KEYS) || containsAny(msg, SPEECH_KEYS) || containsAny(msg, PPT_KEYS)) {
            intentTelemetry.recordIntent("media(规则)");
            log.info("[trace] intent=media reason=规则关键词 sessionId={}", request.getSessionId());
            return Intent.MEDIA_GENERATION;
        }
        // 无明确意图：交给 LLM 理解自然语言（常"换个蓝色""帮我把刚才那张改改"）；失败降级短句粘滞
        return classifyByLlm(request, msg);
    }

    /** 意图遥测快照（供 metrics 端点）。 */
    public java.util.Map<String, Object> intentTelemetrySnapshot() {
        return intentTelemetry.snapshot();
    }

    /** LLM 兜底意图分类：image 时顺带产出融合上下文的完整生图描述。 */
    private Intent classifyByLlm(ChatRequest request, String msg) {
        String sessionId = request.getSessionId();
        long start = System.currentTimeMillis();
        intentTelemetry.recordLlmFallback();
        try {
            ImageSticky s = imageSticky.get(sessionId);
            String ctx = s == null ? "（无最近生图上下文）"
                    : "【最近生成的图片描述】" + s.prompt();
            String out = getClassifier().classify(ctx + "\n【用户消息】" + msg);
            intentTelemetry.recordLlmLatency(System.currentTimeMillis() - start);
            JSONObject j = llmOutputParser.parseLlmJson(out);
            if (j == null) {
                log.warn("LLM 意图分类输出无法解析，降级短句粘滞: {}", out);
                intentTelemetry.recordParseFail();
                return stickToRecentImage(sessionId, msg)
                        ? Intent.MEDIA_GENERATION : Intent.SIMPLE_CHAT;
            }
            String intent = j.getString("intent");
            switch (intent == null ? "chat" : intent) {
                case "image" -> {
                    // 防御式校验：imagePrompt 非空且长度钳制（防超长 prompt 打爆媒体 API）
                    String p = LlmOutputParser.validString(j, "imagePrompt", 500);
                    if (p != null) {
                        pendingImagePrompts.put(sessionId, p);
                    }
                    intentTelemetry.recordIntent("image");
                    return Intent.MEDIA_GENERATION;
                }
                case "tts", "ppt" -> {
                    intentTelemetry.recordIntent(intent);
                    return Intent.MEDIA_GENERATION;
                }
                case "research" -> {
                    intentTelemetry.recordIntent("research");
                    return Intent.RESEARCH;
                }
                default -> {
                    intentTelemetry.recordIntent("chat");
                    return Intent.SIMPLE_CHAT;
                }
            }
        } catch (Exception e) {
            intentTelemetry.recordLlmLatency(System.currentTimeMillis() - start);
            intentTelemetry.recordCallFail();
            log.warn("LLM 意图分类失败，降级短句粘滞: {}", e.getMessage());
            if (stickToRecentImage(sessionId, msg)) {
                return Intent.MEDIA_GENERATION;
            }
            return Intent.SIMPLE_CHAT;
        }
    }

    /** 短句无聊天信号且在粘滞窗口内 → 延续上一张图的生成。 */
    private boolean stickToRecentImage(String sessionId, String msg) {
        if (sessionId == null || msg.length() > 20 || containsAny(msg, CHAT_SIGNAL_KEYS)) {
            return false;
        }
        ImageSticky s = imageSticky.get(sessionId);
        return s != null && System.currentTimeMillis() - s.at() <= IMAGE_STICKY_MS;
    }

    // ======================== 工具方法 ========================

    private String ensureSession(String sessionId) {
        return (sessionId == null || sessionId.isBlank()) ? UUID.randomUUID().toString() : sessionId;
    }

    private MessageWindowChatMemory memoryFor(String id) {
        memoryLastAccess.put(id, System.currentTimeMillis());
        return memoryStore.computeIfAbsent(id,
                k -> MessageWindowChatMemory.builder()
                        .id(k)
                        .maxMessages(20)
                        .chatMemoryStore(fileChatMemoryStore)
                        .build());
    }

    /** 删除会话：清内存缓存 + 删持久化文件 + 清理预算计数。 */
    public void deleteSession(String sessionId) {
        memoryStore.remove(sessionId);
        memoryLastAccess.remove(sessionId);
        fileChatMemoryStore.deleteMessages(sessionId);
        sessionMessageStore.delete(sessionId);
        sessionMetaStore.deleteSession(sessionId);
        imageSticky.remove(sessionId);
        pendingImagePrompts.remove(sessionId);
        if (searchBudgetGuard != null) {
            searchBudgetGuard.clearSession(sessionId);
        }        log.info("会话已删除: {}", sessionId);
    }

    private static boolean containsAny(String text, String... keywords) {
        String lower = text.toLowerCase();
        for (String kw : keywords) {
            if (lower.contains(kw.toLowerCase())) return true;
        }
        return false;
    }

    private static boolean containsAny(String text, List<String> keywords) {
        return containsAny(text, keywords.toArray(new String[0]));
    }

    /** 判断异常是否为客户端主动断开（Broken pipe / Connection reset 及其中文变体），此类情况降级为 debug 日志。 */
    public static boolean isClientDisconnect(Throwable e) {
        while (e != null) {
            String msg = e.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase();
                if (lower.contains("broken pipe") || lower.contains("connection reset")
                        || lower.contains("connection was aborted") || lower.contains("断开的管道")
                        || msg.contains("连接被对方重置") || msg.contains("远程主机强迫关闭")) {
                    return true;
                }
            }
            e = e.getCause();
        }
        return false;
    }
}
