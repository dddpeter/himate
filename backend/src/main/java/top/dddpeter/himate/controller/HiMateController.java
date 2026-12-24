package top.dddpeter.himate.controller;

import top.dddpeter.himate.model.ChatRequest;
import top.dddpeter.himate.model.ChatResponse;
import top.dddpeter.himate.service.HiMateService;
import top.dddpeter.himate.tools.FileStorageService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * HiMate REST + SSE 接口。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class HiMateController {

    private static final Logger log = LoggerFactory.getLogger(HiMateController.class);
    /** 会话展示消息的服务端副本（跨浏览器同步）。 */
    private final top.dddpeter.himate.memory.SessionMessageStore sessionMessageStore;
    /** 会话记忆压缩的检查点归档。 */
    private final top.dddpeter.himate.memory.MemoryCheckpointStore memoryCheckpointStore;
    /** 会话元数据 + 键值配置（SQLite）。 */
    private final top.dddpeter.himate.db.SessionMetaStore sessionMetaStore;
    /** 流式响应专用线程池（有界），避免高并发下 OOM。池满时 CallerRunsPolicy 让 Tomcat 线程自己跑整轮流式，
     *  该线程在流式期间被占住——单用户触发不到，多端同时开流才会碰到，故打 warn 留观测（限频 60s）。 */
    private final java.util.concurrent.atomic.AtomicLong ssePoolFullWarnAt =
            new java.util.concurrent.atomic.AtomicLong();
    private final ExecutorService sseExecutor = new ThreadPoolExecutor(
            4, 32, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "sse-worker");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy()
    ) {
        @Override
        protected void beforeExecute(Thread t, Runnable r) {
            if (getActiveCount() >= getMaximumPoolSize()) {
                long now = System.currentTimeMillis();
                long last = ssePoolFullWarnAt.get();
                if (now - last > 60_000L && ssePoolFullWarnAt.compareAndSet(last, now)) {
                    log.warn("SSE 线程池满，新请求将由 Tomcat 线程同步执行（流式期间占住该线程）: active={} queued={}",
                            getActiveCount(), getQueue().size());
                }
            }
            super.beforeExecute(t, r);
        }
    };

    private final HiMateService service;
    private final FileStorageService fileStorageService;
    /** 会话标题生成（LLM）。 */
    private final top.dddpeter.himate.service.SessionTitleService titleService;
    /** 回合结束后的快捷提示词推荐（LLM 单次短调用）。 */
    private final top.dddpeter.himate.service.PromptSuggestionService promptSuggestionService;
    /** 项目目录（会话归属校验）。 */
    private final top.dddpeter.himate.db.ProjectStore projectStore;
    /** Agent 回合持久化（最近中断回合查询，会话横幅用）。 */
    private final top.dddpeter.himate.db.AgentTurnStore agentTurnStore;
    /** 教训候选待确认清单（PLAN-LESSON-CONFIRM-LITE：拉取为主，SSE 推不出去不补推）。 */
    private final top.dddpeter.himate.db.LessonPendingStore lessonPendingStore;
    /** 教训候选采纳落盘（PLAN-LESSON-CONFIRM-LITE）。 */
    private final top.dddpeter.himate.service.LessonAdoptService lessonAdoptService;
    /** 会话主题轨迹（PLAN-TOPIC-TIMELINE）：只读查询，历史会话无数据返回空数组不补录。 */
    private final top.dddpeter.himate.db.SessionTopicStore sessionTopicStore;

    public HiMateController(HiMateService service,
                                     FileStorageService fileStorageService,
                                     top.dddpeter.himate.config.DependencyHealthChecker healthChecker,
                                     top.dddpeter.himate.memory.SessionMessageStore sessionMessageStore,
                                     top.dddpeter.himate.memory.MemoryCheckpointStore memoryCheckpointStore,
                                     top.dddpeter.himate.db.SessionMetaStore sessionMetaStore,
                                     top.dddpeter.himate.service.SessionTitleService titleService,
                                     top.dddpeter.himate.service.PromptSuggestionService promptSuggestionService,
                                     top.dddpeter.himate.db.ProjectStore projectStore,
                                     top.dddpeter.himate.db.AgentTurnStore agentTurnStore,
                                     top.dddpeter.himate.db.LessonPendingStore lessonPendingStore,
                                     top.dddpeter.himate.service.LessonAdoptService lessonAdoptService,
                                     top.dddpeter.himate.db.SessionTopicStore sessionTopicStore) {
        this.service = service;
        this.fileStorageService = fileStorageService;
        this.healthChecker = healthChecker;
        this.sessionMessageStore = sessionMessageStore;
        this.memoryCheckpointStore = memoryCheckpointStore;
        this.sessionMetaStore = sessionMetaStore;
        this.titleService = titleService;
        this.promptSuggestionService = promptSuggestionService;
        this.projectStore = projectStore;
        this.agentTurnStore = agentTurnStore;
        this.lessonPendingStore = lessonPendingStore;
        this.lessonAdoptService = lessonAdoptService;
        this.sessionTopicStore = sessionTopicStore;
    }

    /** 健康检查。 */
    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of(
                "status", "UP",
                "service", "himate",
                "timestamp", System.currentTimeMillis());
    }

    /** 深度健康自检：LLM/搜索/记忆/MCP 各依赖独立探活。 */
    private final top.dddpeter.himate.config.DependencyHealthChecker healthChecker;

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
        log.info("chat: sessionId={}, messageChars={}", request.getSessionId(),
                request.getMessage() == null ? 0 : request.getMessage().length());
        return service.chat(request);
    }

    /**
     * 流式聊天（SSE）。
     * <p>使用 POST + 请求体（便于携带 sessionId、filePath）；通过 SseEmitter 推送事件。
     * <p>{@code produces} 必须显式带 {@code charset=UTF-8}：否则响应默认按 ISO-8859-1 写出，中文变 '?'。
     */
    @PostMapping(value = "/chat/stream", produces = "text/event-stream;charset=UTF-8")
    public SseEmitter chatStream(@RequestBody ChatRequest request,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-Client-Id",
                    required = false) String clientId) {
        requireMessage(request);
        log.info("chatStream: sessionId={}, messageChars={}, clientId={}", request.getSessionId(),
                request.getMessage() == null ? 0 : request.getMessage().length(), clientId);
        // 超时 0 = 不限时。Tomcat 的 async 超时是「自流开始起的绝对时长」而非空闲计时，
        // 任何正值都会把健康运行中的长流掐断（hub 被摘、BUDGET_EXHAUSTED/自动续跑事件无人
        // 接收）——轮数预算加码后 >5 分钟是长任务常态。上游挂死有模型客户端读超时兜底
        // （onError 走收尾器放锁）；abortStream/看门狗机制保留作防线。
        SseEmitter emitter = new SseEmitter(0L);
        emitter.onTimeout(() -> {
            log.warn("SSE 超时: sessionId={}", request.getSessionId());
            // 上游迟迟不回调时，会话锁不能一直挂着：显式收尾（关闭订阅、移除 hub、解锁）。幂等。
            service.abortStream(request.getSessionId());
            emitter.complete();
        });
        emitter.onCompletion(() -> log.debug("SSE 完成: sessionId={}", request.getSessionId()));
        sseExecutor.execute(() -> {
            try {
                service.chatStream(request, emitter, clientId);
            } catch (Exception e) {
                if (HiMateService.isClientDisconnect(e)) {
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
     * 接入正在运行的会话流（多窗口同步观看）：后开窗口实时观看流式输出。
     * 无进行中的流时直接推 done 收尾。
     */
    @PostMapping(value = "/chat/stream/join", produces = "text/event-stream;charset=UTF-8")
    public SseEmitter joinStream(@RequestBody ChatRequest request) {
        log.info("joinStream: sessionId={}", request.getSessionId());
        // 超时 0：观看连接与被观看的流同生命周期（长任务不受 5 分钟绝对超时掐断）
        SseEmitter emitter = new SseEmitter(0L);
        sseExecutor.execute(() -> {
            try {
                service.joinStream(request.getSessionId(), emitter);
            } catch (Exception e) {
                emitter.completeWithError(e);
            }
        });
        return emitter;
    }

    /**
     * 删除指定会话（清空服务端记忆 + 持久化文件）。前端「删除」已全面改为「归档」，此端点保留给彻底清理。
     */
    @DeleteMapping("/sessions/{sessionId}")
    public Map<String, String> deleteSession(@PathVariable String sessionId) {
        service.deleteSession(sessionId);
        return Map.of("status", "ok");
    }

    /** 归档/恢复会话（前端删除按钮语义 = 归档：隐藏不删，可恢复）。 */
    @PutMapping("/sessions/{sessionId}/archived")
    public Map<String, String> setSessionArchived(@PathVariable String sessionId,
                                                  @RequestBody Map<String, Object> body) {
        boolean archived = Boolean.TRUE.equals(body.get("archived"))
                || "true".equals(String.valueOf(body.get("archived")));
        sessionMetaStore.setArchived(sessionId, archived);
        return Map.of("status", "ok");
    }

    /**
     * 置顶/取消置顶会话（侧栏置顶分区）。仅未归档会话可置顶——已归档会话置顶不生效，
     * 归档动作本身也会清掉置顶标志（见 SessionMetaStore.setArchived）。
     */
    @PutMapping("/sessions/{sessionId}/pinned")
    public Map<String, String> setSessionPinned(@PathVariable String sessionId,
                                                 @RequestBody Map<String, Object> body) {
        boolean pinned = Boolean.TRUE.equals(body.get("pinned"))
                || "true".equals(String.valueOf(body.get("pinned")));
        sessionMetaStore.setPinned(sessionId, pinned);
        return Map.of("status", "ok");
    }

    /**
     * 当前正在流式输出的会话列表（跨浏览器"聊天中"动效与自动接入）。
     * includeStopped=true 时用户已叫停的余热流也列出（带 stopped 标记）——前端
     * 「停止后发消息」的排队重发轮询用；展示/自动接入一律默认不含。
     */
    @GetMapping("/chat/streams/active")
    public List<Map<String, Object>> activeStreams(
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "false") boolean includeStopped) {
        return service.activeStreams(includeStopped);
    }

    /**
     * 会话连线窗口数（在场心跳端点）：调用即登记/续期本窗口在场（X-Client-Id，
     * axios interceptor 全局注入），返回该会话 TTL（15s）内活跃窗口数。
     * 前端随 3s 轮询调用，顶栏显示「N 窗口连线」。
     */
    @GetMapping("/chat/presence")
    public Map<String, Object> presence(
            @org.springframework.web.bind.annotation.RequestParam String sessionId,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-Client-Id",
                    required = false) String clientId) {
        return service.sessionPresence(sessionId, clientId);
    }

    /**
     * 取消某会话正在运行的流（前端「停止」按钮）：脱离 hub 订阅者。
     * 底层生成继续至自然结束、锁保留到收尾器释放——保证取消期间新旧流不并发写会话记忆。
     * 幂等；无进行中的流时为空操作。
     */
    @PostMapping("/chat/stream/cancel")
    public Map<String, String> cancelStream(@RequestBody ChatRequest request) {
        log.info("cancelStream: sessionId={}", request.getSessionId());
        service.cancelStream(request.getSessionId());
        return Map.of("status", "ok");
    }

    /**
     * 生成中插话（不打断）：把用户补充指示注入活跃流，chatRequestTransformer 每轮
     * 出站请求尾部携带，模型从下一轮起看到。无进行中的流时返回 NO_ACTIVE_STREAM，
     * 前端回退为普通发送（等价于流已结束的排队发送）。
     */
    @PostMapping("/chat/interject")
    public Map<String, Object> interject(@RequestBody Map<String, Object> body,
            @org.springframework.web.bind.annotation.RequestHeader(value = "X-Client-Id",
                    required = false) String clientId) {
        String sessionId = (String) body.get("sessionId");
        String message = (String) body.get("message");
        log.info("interject: sessionId={}", sessionId);
        return service.interject(sessionId, message, clientId);
    }

    /** 拉取会话消息的服务端副本（跨浏览器历史同步）。 */
    @GetMapping("/sessions/{sessionId}/messages")
    public Map<String, Object> getSessionMessages(@PathVariable String sessionId) {
        return Map.of("messages", sessionMessageStore.load(sessionId));
    }

    /**
     * 会话任务清单批次（PLAN-TASK-RAIL：todo_write 落库，当前批在前、已封批倒序；
     * 无清单返回空数组不 404，前端据此归零）。与 SSE todo 事件载荷同源（service.todoBatchesOf）。
     */
    @GetMapping("/sessions/{sessionId}/todos")
    public Map<String, Object> getSessionTodos(@PathVariable String sessionId) {
        return Map.of("batches", service.todoBatchesOf(sessionId));
    }

    /**
     * 会话主题轨迹（PLAN-TOPIC-TIMELINE）：主题段序列，前端据此画主题时间轴。
     * 无轨迹（历史会话/刚开始对话）返回空数组而不 404——前端把它当「暂无数据」展示，
     * 不回填历史：回填要对每轮重跑 LLM，成本与历史长度成正比。
     */
    @GetMapping("/sessions/{sessionId}/topics")
    public Map<String, Object> getSessionTopics(@PathVariable String sessionId) {
        return Map.of("topics", sessionTopicStore.list(sessionId));
    }

    /** 全量保存会话消息的服务端副本（前端防抖推送，幂等覆盖）。 */
    @PutMapping("/sessions/{sessionId}/messages")
    public Map<String, String> putSessionMessages(@PathVariable String sessionId,
                                                  @RequestBody Map<String, Object> body) {
        Object messages = body.get("messages");
        if (!(messages instanceof List<?> list)) {
            throw new IllegalArgumentException("messages 必须为数组");
        }
        sessionMessageStore.save(sessionId, List.copyOf(list));
        return Map.of("status", "ok");
    }

    /** 某会话的上下文压缩检查点列表（元数据，不含原文）。 */
    @GetMapping("/sessions/{sessionId}/checkpoints")
    public Map<String, Object> listCheckpoints(@PathVariable String sessionId) {
        return Map.of("checkpoints", memoryCheckpointStore.list(sessionId));
    }

    /**
     * 手动触发会话记忆压缩（前端「立即压缩记忆」）：绕过自动压缩的阈值/冷却，
     * 会话生成中拒绝。同步返回压缩结果，进度事件照常走 SSE notice。
     */
    @PostMapping("/sessions/{sessionId}/compact")
    public Map<String, Object> compactSession(@PathVariable String sessionId) {
        return service.compactSession(sessionId);
    }

    // ==================== 教训候选确认（PLAN-LESSON-CONFIRM-LITE） ====================

    /** 本会话待确认教训候选（旧→新；拉取为主——蒸馏是收尾后异步跑的，SSE 推不出去不补推）。 */
    @GetMapping("/sessions/{sessionId}/lessons/pending")
    public Map<String, Object> listLessonPending(@PathVariable String sessionId) {
        return Map.of("pending", lessonPendingStore.listPending(sessionId));
    }

    /** 采纳一条教训候选（body.scope 可覆盖蒸馏误判）：project 落 docs/lessons+AGENTS 指针行、global 落 MEMORY.md；无归属项目降级 global。 */
    @PostMapping("/lessons/adopt")
    public Map<String, Object> adoptLesson(@RequestBody Map<String, Object> body) {
        Long id = asLong("id", body);
        if (id == null) {
            throw new IllegalArgumentException("id 必填");
        }
        String scope = body.get("scope") == null ? null : String.valueOf(body.get("scope"));
        String outcome = lessonAdoptService.adopt(id, scope);
        if (outcome == null) {
            throw new IllegalArgumentException("候选不存在或已处置: id=" + id);
        }
        return Map.of("status", "adopted", "outcome", outcome);
    }

    /** 丢弃一条教训候选（幂等：不存在/已处置返回 not_found）。 */
    @PostMapping("/lessons/discard")
    public Map<String, Object> discardLesson(@RequestBody Map<String, Object> body) {
        Long id = asLong("id", body);
        if (id == null) {
            throw new IllegalArgumentException("id 必填");
        }
        return lessonAdoptService.discard(id)
                ? Map.of("status", "discarded")
                : Map.of("status", "not_found");
    }

    /** body 数字参数解析（JSON 数字/字符串两种形态都收）。 */
    private static Long asLong(String key, Map<String, Object> body) {
        Object v = body.get(key);
        if (v instanceof Number n) {
            return n.longValue();
        }
        try {
            return v == null ? null : Long.parseLong(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " 必须是数字: " + v);
        }
    }

    /** 某个检查点的原文：上下文压缩前被移出记忆窗口的原始消息。 */
    @GetMapping("/sessions/{sessionId}/checkpoints/{seq}")
    public Map<String, Object> getCheckpoint(@PathVariable String sessionId, @PathVariable int seq) {
        var meta = memoryCheckpointStore.list(sessionId).stream()
                .filter(c -> c.seq() == seq).findFirst();
        if (meta.isEmpty()) {
            throw new IllegalArgumentException("检查点不存在: seq=" + seq);
        }
        return Map.of("checkpoint", meta.get(), "messages", memoryCheckpointStore.messagesAsJson(sessionId, seq));
    }

    /** 历史会话列表（服务端库，跨浏览器可见）。 */
    @GetMapping("/sessions")
    public Map<String, Object> listSessions() {
        return Map.of("sessions", sessionMetaStore.listSessions());
    }

    /** 中断横幅的查询窗口：更久之前的中断不再打扰。 */
    private static final long INTERRUPTED_WINDOW_MS = 24 * 3600_000L;

    /**
     * 会话 24 小时内最近一次被中断的回合（进程重启/崩溃对账产生），供前端渲染
     * 「上次回复被中断」横幅与一键重发。中断后开启过新回合即视为聊天已继续，返回
     * {@code turn} 为 null——横幅只在被打断的回合仍是会话最后一个回合时才显示。
     */
    @GetMapping("/sessions/{sessionId}/turns/latest")
    public Map<String, Object> latestInterruptedTurn(@PathVariable String sessionId) {
        var turn = agentTurnStore.latestInterrupted(sessionId, INTERRUPTED_WINDOW_MS);
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("ok", true);
        body.put("turn", turn.map(t -> Map.<String, Object>of(
                "id", t.id(),
                "status", t.status(),
                "rounds", t.rounds(),
                "userMessage", t.userMessage() == null ? "" : t.userMessage(),
                "taskGoal", t.taskGoal() == null ? "" : t.taskGoal(),
                "family", t.family() == null ? "" : t.family(),
                "createdAt", t.createdAt(),
                "updatedAt", t.updatedAt())).orElse(null));
        return body;
    }

    /** 新增/更新会话元数据（前端会话创建/重命名/排序/移动项目时推送）。 */
    @PutMapping("/sessions/{sessionId}")
    public Map<String, String> putSession(@PathVariable String sessionId,
                                          @RequestBody Map<String, Object> body) {
        String title = String.valueOf(body.getOrDefault("title", "新会话"));
        long createdAt = body.get("createdAt") instanceof Number n ? n.longValue() : System.currentTimeMillis();
        long updatedAt = body.get("updatedAt") instanceof Number n ? n.longValue() : System.currentTimeMillis();
        // 标题来源（可选）：auto=兜底/首条消息、semantic=LLM 语义、user=用户重命名；缺省按 auto
        String titleSource = body.get("titleSource") == null
                ? top.dddpeter.himate.db.SessionMetaStore.TITLE_SOURCE_AUTO : String.valueOf(body.get("titleSource"));
        if (body.containsKey("projectId")) {
            // 项目归属（可选）：null=移出项目（回落未分组）；带值必须是已存在的项目
            String projectId = body.get("projectId") == null ? null : String.valueOf(body.get("projectId"));
            if (projectId != null && projectStore.get(projectId) == null) {
                throw new IllegalArgumentException("项目不存在：" + projectId);
            }
            sessionMetaStore.upsertSessionWithProject(sessionId, title, createdAt, updatedAt, titleSource, projectId);
        } else {
            sessionMetaStore.upsertSession(sessionId, title, createdAt, updatedAt, titleSource);
        }
        return Map.of("status", "ok");
    }

    /**
     * 为会话生成标题（LLM，首轮对话结束后前端调用）：语义化概括核心主题，不限定死字数；
     * 默认档案缺失或调用失败时降级为首条消息句子边界截断。同步返回（单次短调用），落库并回传。
     */
    @PostMapping("/sessions/{sessionId}/title")
    public Map<String, Object> generateTitle(@PathVariable String sessionId) {
        return Map.of("title", titleService.generate(sessionId));
    }

    /**
     * 回合结束后的「快捷提示词」推荐（LLM 单次短调用）。
     * 入参：userText（本轮用户消息）+ assistantText（本轮助手回复）；
     * 出参：{suggestions:[...]}，最多 5 条；失败或无默认档案时返回空数组，前端静默不显示。
     */
    @PostMapping("/suggest-prompts")
    public Map<String, Object> suggestPrompts(@RequestBody Map<String, Object> body) {
        String userText = body == null || body.get("userText") == null
                ? "" : String.valueOf(body.get("userText"));
        String assistantText = body == null || body.get("assistantText") == null
                ? "" : String.valueOf(body.get("assistantText"));
        return Map.of("suggestions", promptSuggestionService.suggest(userText, assistantText));
    }

    /** 读取键值配置（如最近活跃会话）。 */
    @GetMapping("/config/{key}")
    public Map<String, Object> getConfig(@PathVariable String key) {
        String value = sessionMetaStore.getConfig(key);
        return value == null ? Map.of("value", "") : Map.of("value", value);
    }

    /** 写入键值配置。 */
    @PutMapping("/config/{key}")
    public Map<String, String> putConfig(@PathVariable String key, @RequestBody Map<String, Object> body) {
        sessionMetaStore.putConfig(key, String.valueOf(body.getOrDefault("value", "")));
        return Map.of("status", "ok");
    }

    /** 附件总数服务端上限（前端 MAX_ATTACHMENTS=5，放宽余量容纳历史重发/多端场景）。 */
    private static final int MAX_ATTACHMENTS_PER_REQUEST = 8;

    /** 入参校验：message 与 filePath 至少一项非空、附件总数不超上限，违规抛 {@link IllegalArgumentException} → 400。 */
    private static void requireMessage(ChatRequest request) {
        boolean hasMessage = request.getMessage() != null && !request.getMessage().isBlank();
        boolean hasFile = request.getFilePath() != null && !request.getFilePath().isBlank();
        if (!hasMessage && !hasFile) {
            throw new IllegalArgumentException("message 不能为空");
        }
        if (request.getAttachments() != null && request.getAttachments().size() > MAX_ATTACHMENTS_PER_REQUEST) {
            throw new IllegalArgumentException("附件最多 " + MAX_ATTACHMENTS_PER_REQUEST + " 个");
        }
    }

    /** 允许上传的文件扩展名白名单（仅 OOXML：解析器 XWPF/XSLF 不支持 .doc/.ppt 老格式）。 */
    private static final Set<String> ALLOWED_EXTENSIONS = Set.of(
            ".pdf", ".docx", ".pptx", ".txt",
            ".png", ".jpg", ".jpeg", ".webp", ".gif"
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
        return top.dddpeter.himate.tools.FileTypeDetector.guess(name);
    }

    @PreDestroy
    public void shutdown() {
        log.info("关闭 SSE 线程池...");
        sseExecutor.shutdown();
        try {
            if (!sseExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                sseExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            sseExecutor.shutdownNow();
        }
    }
}
