package com.example.digitalemployee.service;

import com.example.digitalemployee.media.MediaResult;
import com.example.digitalemployee.model.ChatRequest;
import com.example.digitalemployee.model.ChatResponse;
import com.example.digitalemployee.model.Intent;
import com.example.digitalemployee.model.SseEvent;
import com.example.digitalemployee.tools.DocumentTools;
import com.example.digitalemployee.tools.MediaTools;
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
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 数字员工核心编排服务。
 *
 * <p>职责：
 * <ol>
 *   <li>意图识别（规则匹配，不消耗 LLM token）</li>
 *   <li>按意图路由到对应 AiService / 工具</li>
 *   <li>提供同步 {@link #chat} 与流式 {@link #chatStream}</li>
 * </ol>
 */
@Service
public class DigitalEmployeeService {

    private static final Logger log = LoggerFactory.getLogger(DigitalEmployeeService.class);

    private final dev.langchain4j.model.chat.ChatModel chatModel;
    private final StreamingChatModel streamingChatModel;
    private final McpToolProvider mcpToolProvider;
    private final DocumentTools documentTools;
    private final MediaTools mediaTools;
    /** SearXNG 搜索工具（可选，未启用时为 null）。 */
    private final WebSearchTool webSearchTool;
    /** OpenViking 共享记忆工具（可选，openviking.enabled=false 时为 null）。 */
    private final com.example.digitalemployee.memory.MemoryTools memoryTools;
    /** 会话记忆文件持久化。 */
    private final com.example.digitalemployee.memory.FileChatMemoryStore fileChatMemoryStore;
    /**
     * 公共 demo 端点（langchain4j.dev）的流式响应不支持中文（返回 '?'）。
     * 为 true 时，流式接口降级为「同步调用 + 分句推送」，保证 demo 场景中文正常。
     * 接入真实 LLM 后置 false 即恢复真正的 token 流式。
     */
    private final boolean syncStreamFallback;

    /** 每个会话独立的聊天记忆窗口（简化实现，未持久化）。 */
    private final ConcurrentHashMap<String, MessageWindowChatMemory> memoryStore = new ConcurrentHashMap<>();
    /** 缓存已构建的同步 AiService 实例（按用途区分），避免每次请求重建。 */
    private volatile DigitalEmployeeAssistant cachedChatAssistant;
    private volatile DigitalEmployeeAssistant cachedResearchAssistant;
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
    /** memory 最后访问时间戳。 */
    private final ConcurrentHashMap<String, Long> memoryLastAccess = new ConcurrentHashMap<>();

    public DigitalEmployeeService(dev.langchain4j.model.chat.ChatModel chatModel,
                                  StreamingChatModel streamingChatModel,
                                  McpToolProvider mcpToolProvider,
                                  DocumentTools documentTools,
                                  MediaTools mediaTools,
                                  ObjectProvider<WebSearchTool> webSearchToolProvider,
                                  ObjectProvider<com.example.digitalemployee.memory.MemoryTools> memoryToolsProvider,
                                  com.example.digitalemployee.memory.FileChatMemoryStore fileChatMemoryStore,
                                  org.springframework.core.env.Environment env) {
        this.chatModel = chatModel;
        this.streamingChatModel = streamingChatModel;
        this.mcpToolProvider = mcpToolProvider;
        this.documentTools = documentTools;
        this.mediaTools = mediaTools;
        this.webSearchTool = webSearchToolProvider.getIfAvailable();
        this.memoryTools = memoryToolsProvider.getIfAvailable();
        this.fileChatMemoryStore = fileChatMemoryStore;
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

    public ChatResponse chat(ChatRequest request) {
        String sessionId = ensureSession(request.getSessionId());
        request.setSessionId(sessionId);
        Intent intent = classifyIntent(request);

        return switch (intent) {
            case FILE_QA -> handleFileQa(request, sessionId);
            case RESEARCH -> handleResearch(request, sessionId);
            case MEDIA_GENERATION -> handleMedia(request, sessionId);
            case SIMPLE_CHAT -> handleSimpleChat(request, sessionId);
        };
    }

    private ChatResponse handleSimpleChat(ChatRequest request, String sessionId) {
        DigitalEmployeeAssistant assistant = getChatAssistant();
        String answer = assistant.chat(request.getMessage(), sessionId);
        return ChatResponse.text(answer, sessionId);
    }

    /** 懒加载并缓存通用聊天 AiService（线程安全）。 */
    private DigitalEmployeeAssistant getChatAssistant() {
        if (cachedChatAssistant == null) {
            synchronized (this) {
                if (cachedChatAssistant == null) {
                    var builder = AiServices.builder(DigitalEmployeeAssistant.class)
                            .chatModel(chatModel)
                            .chatMemoryProvider(id -> memoryFor(id.toString()));
                    registerMemoryTools(builder);
                    cachedChatAssistant = builder.build();
                }
            }
        }
        return cachedChatAssistant;
    }

    /** 懒加载并缓存调研 AiService（带 MCP + SearXNG + 记忆工具）。 */
    private DigitalEmployeeAssistant getResearchAssistant() {
        if (cachedResearchAssistant == null) {
            synchronized (this) {
                if (cachedResearchAssistant == null) {
                    var builder = AiServices.builder(DigitalEmployeeAssistant.class)
                            .chatModel(chatModel)
                            .chatMemoryProvider(id -> memoryFor(id.toString()))
                            .toolProvider(mcpToolProvider)
                            .maxToolCallingRoundTrips(12);
                    registerSearchTool(builder);
                    registerMemoryTools(builder);
                    cachedResearchAssistant = builder.build();
                }
            }
        }
        return cachedResearchAssistant;
    }

    private ChatResponse handleFileQa(ChatRequest request, String sessionId) {
        String text;
        try {
            text = documentTools.parseDocument(request.getFilePath(), request.getFileType());
        } catch (Exception e) {
            return ChatResponse.text("文件解析失败: " + e.getMessage(), sessionId);
        }
        // 文件问答也接入会话记忆，支持多轮追问
        DigitalEmployeeAssistant assistant = AiServices.builder(DigitalEmployeeAssistant.class)
                .chatModel(chatModel)
                .chatMemoryProvider(id -> memoryFor(id.toString()))
                .build();
        String answer = assistant.answerAboutDocument(text, request.getMessage());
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
                            .chatMemoryProvider(id -> memoryFor(id.toString()));
                    registerMemoryTools(builder);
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

    private ChatResponse handleMedia(ChatRequest request, String sessionId) {
        String msg = request.getMessage();
        if (containsAny(msg, "图片", "画", "图", "image")) {
            return mediaResponse(sessionId, mediaTools.generateImageFile(msg, "realistic"), "已为你生成图片", "图片生成失败");
        }
        if (containsAny(msg, "语音", "朗读", "tts", "audio")) {
            return mediaResponse(sessionId, mediaTools.generateSpeechFile(msg, "female"), "已为你生成语音", "语音生成失败");
        }
        if (containsAny(msg, "ppt", "演示文稿", "幻灯片", "PPT")) {
            return mediaResponse(sessionId, mediaTools.generatePptFile(msg), "已为你生成 PPT", "PPT 生成失败");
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
                return;
            }

            if (syncStreamFallback) {
                // demo 端点不支持流式中文 → 同步调用 + 分句推送
                streamSyncFallback(request, sessionId, intent, emitter);
            } else if (intent == Intent.RESEARCH) {
                // 带工具的流式：LLM 可自主调用 MCP + SearXNG + 记忆工具（缓存实例）
                if (cachedStreamResearchAssistant == null) {
                    synchronized (this) {
                        if (cachedStreamResearchAssistant == null) {
                            var builder = AiServices.builder(StreamingAssistant.class)
                                    .streamingChatModel(streamingChatModel)
                                    .chatMemoryProvider(id -> memoryFor(id.toString()))
                                    .toolProvider(mcpToolProvider)
                                    .maxToolCallingRoundTrips(12);
                            registerSearchTool(builder);
                            registerMemoryTools(builder);
                            cachedStreamResearchAssistant = builder.build();
                        }
                    }
                }
                streamToken(cachedStreamResearchAssistant.chat(request.getMessage(), sessionId), emitter, sessionId);
            } else if (intent == Intent.FILE_QA) {
                // 文档问答流式：解析文档文本注入模板，逐 token 推送（修复：原落入 SIMPLE_CHAT 分支未注入文档）
                String docText;
                try {
                    docText = documentTools.parseDocument(request.getFilePath(), request.getFileType());
                } catch (Exception e) {
                    log.warn("文档解析失败: {}", e.getMessage());
                    emitter.send(SseEvent.error("文件解析失败: " + e.getMessage()));
                    emitter.send(SseEvent.done(sessionId));
                    emitter.complete();
                    return;
                }
                streamToken(getStreamChatAssistant().chatAboutDocument(docText, request.getMessage(), sessionId), emitter, sessionId);
            } else {
                // 简单聊天（缓存实例 + 记忆工具）
                streamToken(getStreamChatAssistant().chat(request.getMessage(), sessionId), emitter, sessionId);
            }
        } catch (Exception e) {
            if (isClientDisconnect(e)) {
                log.debug("SSE 客户端断开: sessionId={}", sessionId);
            } else {
                log.error("流式处理失败", e);
            }
            try {
                emitter.send(SseEvent.error(e.getMessage()));
            } catch (Exception ignored) {}
            emitter.completeWithError(e);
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

    private void streamToken(dev.langchain4j.service.TokenStream stream, SseEmitter emitter, String sessionId) {
        stream.onPartialResponse(token -> {
                    try {
                        emitter.send(SseEvent.text(token));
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
                        emitter.send(SseEvent.toolCall(id, req.name(), req.arguments()));
                    } catch (Exception ignored) {}
                })
                .onToolExecuted(toolExecution -> {
                    // 工具调用结束
                    try {
                        dev.langchain4j.agent.tool.ToolExecutionRequest req = toolExecution.request();
                        String id = req.id() == null ? req.name() : req.id();
                        emitter.send(SseEvent.toolResult(id, req.name(), toolExecution.result()));
                    } catch (Exception ignored) {}
                })
                .onCompleteResponse(resp -> {
                    try {
                        emitter.send(SseEvent.done(sessionId));
                    } catch (Exception ignored) {}
                    emitter.complete();
                })
                .onError(err -> {
                    try {
                        emitter.send(SseEvent.error(err.getMessage()));
                    } catch (Exception ignored) {}
                    emitter.completeWithError(err);
                })
                .start();
    }

    // ======================== 意图识别（规则） ========================

    private Intent classifyIntent(ChatRequest request) {
        if (request.getFilePath() != null && !request.getFilePath().isBlank()) {
            return Intent.FILE_QA;
        }
        String msg = request.getMessage() == null ? "" : request.getMessage().toLowerCase();
        if (containsAny(msg, "调研", "研究", "分析", "research", "调查")) {
            return Intent.RESEARCH;
        }
        if (containsAny(msg, "生成图片", "画一", "画图", "帮我画", "生成图")) {
            return Intent.MEDIA_GENERATION;
        }
        if (containsAny(msg, "语音", "朗读", "tts", "转语音")) {
            return Intent.MEDIA_GENERATION;
        }
        if (containsAny(msg, "ppt", "演示文稿", "幻灯片", "做演示")) {
            return Intent.MEDIA_GENERATION;
        }
        return Intent.SIMPLE_CHAT;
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

    /** 删除会话：清内存缓存 + 删持久化文件。 */
    public void deleteSession(String sessionId) {
        memoryStore.remove(sessionId);
        memoryLastAccess.remove(sessionId);
        fileChatMemoryStore.deleteMessages(sessionId);
        log.info("会话已删除: {}", sessionId);
    }

    private static boolean containsAny(String text, String... keywords) {
        String lower = text.toLowerCase();
        for (String kw : keywords) {
            if (lower.contains(kw.toLowerCase())) return true;
        }
        return false;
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
