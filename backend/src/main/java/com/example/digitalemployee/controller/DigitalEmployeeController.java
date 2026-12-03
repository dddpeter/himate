package com.example.digitalemployee.controller;

import com.example.digitalemployee.model.ChatRequest;
import com.example.digitalemployee.model.ChatResponse;
import com.example.digitalemployee.service.DigitalEmployeeService;
import com.example.digitalemployee.tools.FileStorageService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 数字员工 REST + SSE 接口。
 */
@RestController
@RequestMapping("/api/v1/comate")
public class DigitalEmployeeController {

    private static final Logger log = LoggerFactory.getLogger(DigitalEmployeeController.class);
    /** 流式响应专用线程池（有界），避免高并发下 OOM。 */
    private final ExecutorService SSE_EXECUTOR = new ThreadPoolExecutor(
            4, 32, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "sse-worker");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy()
    );

    private final DigitalEmployeeService service;
    private final FileStorageService fileStorageService;

    public DigitalEmployeeController(DigitalEmployeeService service,
                                     FileStorageService fileStorageService,
                                     com.example.digitalemployee.config.DependencyHealthChecker healthChecker) {
        this.service = service;
        this.fileStorageService = fileStorageService;
        this.healthChecker = healthChecker;
    }

    /** 健康检查。 */
    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of(
                "status", "UP",
                "service", "comate",
                "timestamp", System.currentTimeMillis());
    }

    /** 深度健康自检：LLM/搜索/记忆/MCP 各依赖独立探活。 */
    private final com.example.digitalemployee.config.DependencyHealthChecker healthChecker;

    @GetMapping("/health/deep")
    public Map<String, Object> healthDeep() {
        Map<String, Object> result = new java.util.LinkedHashMap<>(healthChecker.check());
        result.put("timestamp", System.currentTimeMillis());
        return result;
    }

    /** 意图分类遥测快照（Hello-Agents 12 章：生产监控指标）。 */
    @GetMapping("/metrics")
    public Map<String, Object> metrics() {
        return service.intentTelemetrySnapshot();
    }

    /** 同步聊天。 */
    @PostMapping("/chat")
    public ChatResponse chat(@RequestBody ChatRequest request) {
        requireMessage(request);
        log.info("chat: sessionId={}, message={}", request.getSessionId(), request.getMessage());
        return service.chat(request);
    }

    /**
     * 流式聊天（SSE）。
     * <p>使用 POST + 请求体（便于携带 sessionId、filePath）；通过 SseEmitter 推送事件。
     * <p>{@code produces} 必须显式带 {@code charset=UTF-8}：否则响应默认按 ISO-8859-1 写出，中文变 '?'。
     */
    @PostMapping(value = "/chat/stream", produces = "text/event-stream;charset=UTF-8")
    public SseEmitter chatStream(@RequestBody ChatRequest request) {
        requireMessage(request);
        log.info("chatStream: sessionId={}, message={}", request.getSessionId(), request.getMessage());
        // 超时 5 分钟，覆盖长调研场景
        SseEmitter emitter = new SseEmitter(5 * 60 * 1000L);
        emitter.onTimeout(() -> {
            log.warn("SSE 超时: sessionId={}", request.getSessionId());
            emitter.complete();
        });
        emitter.onCompletion(() -> log.debug("SSE 完成: sessionId={}", request.getSessionId()));
        SSE_EXECUTOR.execute(() -> {
            try {
                service.chatStream(request, emitter);
            } catch (Exception e) {
                if (DigitalEmployeeService.isClientDisconnect(e)) {
                    log.debug("SSE 客户端断开: sessionId={}", request.getSessionId());
                } else {
                    log.error("SSE 执行异常", e);
                }
                emitter.completeWithError(e);
            }
        });
        return emitter;
    }

    /**
     * 删除指定会话（清空服务端记忆 + 持久化文件）。
     */
    @DeleteMapping("/sessions/{sessionId}")
    public Map<String, String> deleteSession(@PathVariable String sessionId) {
        service.deleteSession(sessionId);
        return Map.of("status", "ok");
    }

    /** 入参校验：message 与 filePath 至少一项非空，否则 400。 */
    private static void requireMessage(ChatRequest request) {
        boolean hasMessage = request.getMessage() != null && !request.getMessage().isBlank();
        boolean hasFile = request.getFilePath() != null && !request.getFilePath().isBlank();
        if (!hasMessage && !hasFile) {
            throw new IllegalArgumentException("message 不能为空");
        }
    }

    /** 允许上传的文件扩展名白名单（仅 OOXML：解析器 XWPF/XSLF 不支持 .doc/.ppt 老格式）。 */
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(
            ".pdf", ".docx", ".pptx", ".txt"
    );

    /**
     * 文件上传，返回服务端文件名（供 chat.filePath 使用）。
     */
    @PostMapping("/upload")
    public ResponseEntity<?> upload(@RequestParam("file") MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "文件为空"));
        }
        String original = file.getOriginalFilename();
        if (original == null || original.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "文件名为空"));
        }
        String lower = original.toLowerCase();
        boolean allowed = ALLOWED_EXTENSIONS.stream().anyMatch(lower::endsWith);
        if (!allowed) {
            return ResponseEntity.badRequest().body(Map.of(
                    "error", "不支持的文件类型，仅支持: " + String.join(", ", ALLOWED_EXTENSIONS)));
        }
        String filename = fileStorageService.store(file);
        String fileType = guessType(original);
        log.info("upload: {} → {} ({})", original, filename, fileType);
        return ResponseEntity.ok(Map.of(
                "filePath", filename,
                "fileName", original,
                "fileType", fileType));
    }

    private String guessType(String name) {
        if (name == null) return "unknown";
        String lower = name.toLowerCase();
        if (lower.endsWith(".pdf")) return "pdf";
        if (lower.endsWith(".docx") || lower.endsWith(".doc")) return "word";
        if (lower.endsWith(".pptx") || lower.endsWith(".ppt")) return "ppt";
        if (lower.endsWith(".txt")) return "txt";
        return "unknown";
    }

    @PreDestroy
    public void shutdown() {
        log.info("关闭 SSE 线程池...");
        SSE_EXECUTOR.shutdown();
        try {
            if (!SSE_EXECUTOR.awaitTermination(5, TimeUnit.SECONDS)) {
                SSE_EXECUTOR.shutdownNow();
            }
        } catch (InterruptedException e) {
            SSE_EXECUTOR.shutdownNow();
        }
    }
}
