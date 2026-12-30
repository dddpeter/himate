package top.dddpeter.himate.service;

import top.dddpeter.himate.media.MediaResult;
import com.alibaba.fastjson2.JSONObject;
import top.dddpeter.himate.model.ChatRequest;
import top.dddpeter.himate.model.ChatResponse;
import top.dddpeter.himate.model.Intent;
import top.dddpeter.himate.model.ModelProfile;
import top.dddpeter.himate.model.SseEvent;
import top.dddpeter.himate.tools.DocumentTools;
import top.dddpeter.himate.tools.MediaTools;
import dev.langchain4j.service.AiServices;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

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

    private final AssistantRegistry registry;
    private final top.dddpeter.himate.config.ModelFactory modelFactory;
    private final top.dddpeter.himate.config.AiConfig aiConfig;
    private final ModelProfileCatalog profileCatalog;
    private final DocumentTools documentTools;
    /** 本地上传文件存取（图片理解需要解析出绝对路径）。 */
    private final top.dddpeter.himate.tools.FileStorageService fileStorageService;
    private final MediaTools mediaTools;
    /** 会话展示消息的服务端副本（跨浏览器同步）。 */
    private final top.dddpeter.himate.memory.SessionMessageStore sessionMessageStore;
    /** 会话元数据 + 键值配置（SQLite）。 */
    private final top.dddpeter.himate.db.SessionMetaStore sessionMetaStore;
    private final AgentRoundTracker roundTracker;
    /** Agent 回合持久化（日志性质：落盘失败不影响对话）。 */
    private final top.dddpeter.himate.db.AgentTurnStore turnStore;
    private final top.dddpeter.himate.db.TodoStore todoStore;
    /** A2A 任务表（PLAN-A2A）：deleteSession 级联清理；可选注入（纯内存单测无此 Bean 时为 null）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.a2a.A2aTaskStore a2aTaskStore;
    /** 任务清单工具（todo_write）：onToolExecuted 检测到该工具成功落库后读回清单发 todo 事件。 */
    private final top.dddpeter.himate.tools.TodoTools todoTools;
    /** 回合级工作阶段（PLAN-AUTO-PLAN-EXECUTE）：可选注入（纯内存单测无此 Bean 时为 null，阶段机制整体跳过）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.chat.WorkStageService workStages;
    /** LLM 瞬态重试的事件通道（PLAN-AUTO-PLAN-EXECUTE T6）：可选注入——重试时往本会话推过程事件。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.llm.LlmTransientRetry llmTransientRetry;
    /** 停止信号登记表（真停止：工具边界立即自杀）——工具层与 cancelStream 共用。 */
    private final StopSignalRegistry stopSignals;
    /** 在途 LLM 流取消表（真停止·物理掐断）：cancelStream 经它关流断连。 */
    private final top.dddpeter.himate.llm.LlmStreamCancellation llmCancellation;
    /** 会话级互斥锁：同一会话同时只处理一个请求（AtomicBoolean：流式链路的锁要在 TokenStream 回调线程上释放）。 */
    private final ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicBoolean> sessionLocks =
            new ConcurrentHashMap<>();
    /** 会话流广播器：sessionId → 正在运行的流（多窗口同会话观看）。 */
    private final ConcurrentHashMap<String, StreamHub> streamHubs = new ConcurrentHashMap<>();
    /**
     * 统一运行态登记表（PLAN-UNIFIED-RUNTIME-STATE R6.1）：sessionId → 当前占锁回合。
     * 覆盖 chat 流与媒体回合（媒体回合此前不进任何列表，观看端全程错显「已处理」）——
     * 本表是 busy/插话门禁/全员刹车的单一事实源。生命周期与会话锁同步：拿锁登记、
     * release（放锁）出表；隔离口径沿用绑定表 (channelType, chatId) → sessionId，
     * 各聊天互不相交。TTL 惰性收割兜死锁（见 {@link #LEASE_TTL_MS}）。
     */
    private final ConcurrentHashMap<String, RuntimeEntry> runtimeStreams = new ConcurrentHashMap<>();
    /**
     * 无续租租约 TTL：条目超过该时长无任何事件（token/工具/媒体步骤）即视为挂死，
     * 读取方（activeStreams 惰性收割）强制掐断+出表+放锁。量的是「无进展时长」而非
     * 回合年龄——正常流每 token 续租永不触发。取值=前端 SSE 5 分钟超时（对齐：
     * 前端都断了的流没资格占锁），≥2.5× 最大无中间事件单调用（文生图 120s）。
     */
    static final long LEASE_TTL_MS = 5 * 60 * 1000L;
    /** 生效租约 TTL（单测可调短）。 */
    long leaseTtlMs = LEASE_TTL_MS;
    /**
     * 窗口在场表（会话连线窗口计数，2026-12-10）：sessionId → (clientId → lastSeenMs)。
     * 数据源=前端 3s 轮询 /chat/presence 心跳（axios 全局注入 X-Client-Id，每窗口/标签
     * 独立 clientId）；TTL 惰性收割（窗口关闭/断网心跳停 → 15s 内掉线），deleteSession
     * 级联清理。渠道观察者无 clientId 不计数——口径为「桌面端 Web 窗口」，含当前窗口自己。
     */
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, Long>> sessionPresence =
            new ConcurrentHashMap<>();
    /** 在场 TTL：3s 心跳 × 5 次容错（网络抖动/标签页挂起不闪断）。 */
    static final long PRESENCE_TTL_MS = 15 * 1000L;
    /** 生效在场 TTL（单测可调短）。 */
    long presenceTtlMs = PRESENCE_TTL_MS;
    /**
     * 渠道流式回合观察者：sessionId → StreamCardObserver（PLAN-FEISHU-STREAMING-CARD §3.3）。
     * 生命周期与会话锁同步：chatStreamObserved 注册、notifyObserverFinal 摘除（幂等，done 双守卫）；
     * 本地 SSE 回合不注册，全部挂点零开销旁路。
     */
    private final ConcurrentHashMap<String, StreamCardObserver> streamObservers = new ConcurrentHashMap<>();
    /**
     * 会话流的收尾控制：sessionId → StreamFinale（abort/detach/release 三段分离）。
     * SSE 超时时 abortStream 只走 abort()（幽灵流保活：不摘挂件，仅登记看门狗）——
     * 锁与回合终态留给幽灵流自己的自然收尾（完整摘除+放锁），杜绝"放锁的幽灵流"并发写记忆。
     */
    private final ConcurrentHashMap<String, StreamFinale> streamFinishers = new ConcurrentHashMap<>();
    /**
     * 叫停兑底看门狗登记表：回合尚未走到 streamToken（收尾器未登记）时，cancelStream 用它
     * 保证 STOP_GRACE_MS 后至少有一次强制放锁（幂等防重复登记）。收尾器登记后由标准宽限窗接管。
     */
    /** 前置叫停看门狗槽位：值=登记时的 hub 快照（复审 Y1——布尔会让跨代际 cancel 偷走槽位，新回合失去兜底）。 */
    private final ConcurrentHashMap<String, StreamHub> preStreamStopWatchdogs = new ConcurrentHashMap<>();
    /** 用户停止后余热幽灵流的锁归还宽限窗：窗内自然收尾照常，超时看门狗强制放锁。 */
    static final long STOP_GRACE_MS = 15_000L;
    /** 幽灵流看门狗：abort 后仍未自然收尾的流，到点强制放锁（单守护线程足够）。 */
    private final ScheduledExecutorService ghostWatchdog = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ghost-stream-watchdog");
        t.setDaemon(true);
        return t;
    });
    /** 研究链路每会话搜索调用硬预算（application.yml 可覆盖）。 */
    private final int researchMaxSearches;
    /** Agent 参数（轮数预算/自动续跑）：BUDGET_EXHAUSTED 事件载荷与 progress 轮数上限读取。 */
    private final top.dddpeter.himate.config.AgentTuningSettings tuningSettings;
    /** 会话级对话模式（ask/plan/craft，PLAN-CAPABILITY-UPGRADES 二）。 */
    private final top.dddpeter.himate.chat.ChatModeService chatModeService;
    /** plan 模式计划自动存档（PLAN-PLAN-MODE-AUTOSAVE）。 */
    private final top.dddpeter.himate.chat.PlanArchiveService planArchive;
    /** 对话主题轨迹（PLAN-TOPIC-TIMELINE）：回合收尾异步判定是否换题。 */
    private final TopicDriftService topicDrift;
    /** 定时任务调度（删除会话时级联清理该会话的任务）。 */
    private final top.dddpeter.himate.cron.CronManager cronManager;
    /** 本地命令/文件写入确认登记处：断线重连补发确认卡的数据源。 */
    private final top.dddpeter.himate.tools.ShellConfirmService confirmService;
    /** 教训观察记录器（PLAN-LESSON-PIPELINE 阶段 1）：入口用户纠正钩子。 */
    private final top.dddpeter.himate.config.LessonObservationRecorder lessonRecorder;
    /** 教训蒸馏服务（PLAN-LESSON-PIPELINE 阶段 2）：会话收尾 COMPLETED 异步触发。 */
    private final LessonDistillService lessonDistill;
    /** hook 编排（PLAN-HOOKS）：UserPromptSubmit/SessionStart/Stop 门禁与轨迹；可为 null（测试）。 */
    private final top.dddpeter.himate.hooks.HookService hooks;
    /** 蒸馏执行器：异步触发不阻塞解锁，单守护线程（蒸馏失败静默，主对话零感知）。 */
    private final java.util.concurrent.ExecutorService lessonDistillExecutor =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "lesson-distill");
                t.setDaemon(true);
                return t;
            });

    public HiMateService(AssistantRegistry registry,
                                  top.dddpeter.himate.config.ModelFactory modelFactory,
                                  top.dddpeter.himate.config.AiConfig aiConfig,
                                  ModelProfileCatalog profileCatalog,
                                  DocumentTools documentTools,
                                  top.dddpeter.himate.tools.FileStorageService fileStorageService,
                                  MediaTools mediaTools,
                                  top.dddpeter.himate.memory.SessionMessageStore sessionMessageStore,
                                  top.dddpeter.himate.db.SessionMetaStore sessionMetaStore,
                                  AgentRoundTracker roundTracker,
                                  top.dddpeter.himate.db.AgentTurnStore turnStore,
                                  top.dddpeter.himate.db.TodoStore todoStore,
                                  top.dddpeter.himate.tools.TodoTools todoTools,
                                  StopSignalRegistry stopSignals,
                                  top.dddpeter.himate.llm.LlmStreamCancellation llmCancellation,
                                  top.dddpeter.himate.config.AgentTuningSettings tuningSettings,
                                  top.dddpeter.himate.chat.ChatModeService chatModeService,
                                  top.dddpeter.himate.chat.PlanArchiveService planArchive,
                                  TopicDriftService topicDrift,
                                  top.dddpeter.himate.cron.CronManager cronManager,
                                  top.dddpeter.himate.tools.ShellConfirmService confirmService,
                                  top.dddpeter.himate.config.LessonObservationRecorder lessonRecorder,
                                  LessonDistillService lessonDistill,
                                  top.dddpeter.himate.hooks.HookService hookService,
                                  org.springframework.core.env.Environment env) {
        this.tuningSettings = tuningSettings;
        this.chatModeService = chatModeService;
        this.planArchive = planArchive;
        this.topicDrift = topicDrift;
        this.cronManager = cronManager;
        this.confirmService = confirmService;
        this.lessonRecorder = lessonRecorder;
        this.lessonDistill = lessonDistill;
        this.hooks = hookService;
        this.registry = registry;
        this.modelFactory = modelFactory;
        this.aiConfig = aiConfig;
        this.profileCatalog = profileCatalog;
        this.documentTools = documentTools;
        this.fileStorageService = fileStorageService;
        this.mediaTools = mediaTools;
        this.sessionMessageStore = sessionMessageStore;
        this.sessionMetaStore = sessionMetaStore;
        this.roundTracker = roundTracker;
        this.turnStore = turnStore;
        this.todoStore = todoStore;
        this.todoTools = todoTools;
        this.stopSignals = stopSignals;
        this.llmCancellation = llmCancellation;
        this.researchMaxSearches = env.getProperty("agent.research.max-searches", Integer.class, 8);
        if (!modelFactory.streamingCapable(null)) {
            log.warn("默认档案为 demo 端点，流式接口将降级为同步调用+分句推送（demo 端点不支持流式中文）");
        }
    }

    // ==================== 模型档案解析 ====================

    record ProfileRef(String id, top.dddpeter.himate.model.ModelProfile profile) {}

    /**
     * 解析请求的模型档案：modelId 空/未知（含被删除后的陈旧 id）一律回退默认档案，
     * 只打 WARN 不报错——前端可能还挂着已删除档案的选择。
     * 默认档案同时从 DB 指针解析出 profile 本体（供 usage 上下文窗口等元数据使用）；
     * 指针缺失时保持 null（demo 兜底链路自行处理）。
     */
    private ProfileRef resolveProfile(ChatRequest request) {
        String modelId = request.getModelId();
        if (modelId == null || modelId.isBlank() || AssistantRegistry.DEFAULT_PROFILE_ID.equals(modelId)) {
            return new ProfileRef(AssistantRegistry.DEFAULT_PROFILE_ID, aiConfig.defaultProfile());
        }
        var profile = profileCatalog.findById(modelId);
        if (profile == null) {
            log.warn("模型档案不存在，回退默认: modelId={}", modelId);
            return new ProfileRef(AssistantRegistry.DEFAULT_PROFILE_ID, aiConfig.defaultProfile());
        }
        return new ProfileRef(modelId, profile);
    }

    // ======================== 运行态登记表（PLAN-UNIFIED-RUNTIME-STATE R6.1） ========================

    /** 运行态条目：一次占锁回合（chat 流或媒体回合）。续租戳/叫停戳/收尾戳可变，其余登记即固定。 */
    static final class RuntimeEntry {
        final String ownerId;
        final String kind;
        final long startedAt;
        final String userMessage;
        /** 最近一次进展（token/工具/媒体步骤）时刻——TTL 收割依据。 */
        volatile long lastRenewedAt;
        /** 用户叫停时刻（余热态标记）；0=未叫停。 */
        volatile long stoppedAt;
        /** 收尾期标记：detach 开工即置位（done/error 终态已发出或即将发出）——此后 interject 一律拒绝（收尾期降级排队，2026-12-15）。 */
        volatile boolean closing;

        RuntimeEntry(String ownerId, String kind, long startedAt, String userMessage) {
            this.ownerId = ownerId == null ? "" : ownerId.trim();
            this.kind = kind;
            this.startedAt = startedAt;
            this.userMessage = userMessage == null ? "" : userMessage;
            this.lastRenewedAt = startedAt;
            this.stoppedAt = 0L;
        }

        boolean userStopped() {
            return stoppedAt != 0L;
        }

        /** 幂等叫停戳：首次置位返回 true（收割/取消并发防重）。 */
        synchronized boolean stoppedAtStamp() {
            if (stoppedAt != 0L) {
                return false;
            }
            stoppedAt = System.currentTimeMillis();
            return true;
        }

        boolean isClosing() {
            return closing;
        }

        /** 收尾期置位（幂等）：detach 与登记表出表放锁之间的窗口内，interject 一律拒绝（降级排队）。 */
        void markClosing() {
            closing = true;
        }
    }

    /** 拿锁成功后登记运行态（chat 流在 createHub、媒体回合在开工点）；返回条目供收尾出表。 */
    private RuntimeEntry beginRuntimeStream(String sessionId, String clientId, String kind, String userMessage) {
        RuntimeEntry entry = new RuntimeEntry(clientId, kind, System.currentTimeMillis(), userMessage);
        runtimeStreams.put(sessionId, entry);
        return entry;
    }

    /** 进展续租（TTL 惰性收割的免死金牌）：流事件/媒体步骤回调内联调用；条目已出表则空转。
     *  onIntermediateResponse 与 onToolExecuted 相邻（间隙毫秒级）不续租；最长静默段=单工具
     *  执行（≤120s）或单轮 LLM（readTimeout 60s），均远小于租约 300s。 */
    private void renewRuntimeStream(String sessionId) {
        RuntimeEntry entry = runtimeStreams.get(sessionId);
        if (entry != null) {
            entry.lastRenewedAt = System.currentTimeMillis();
        }
    }

    /** 条目出表（两参 remove=世代所有权：被收割/顶替后的迟到回调不误删新回合条目）。 */
    private void endRuntimeStream(String sessionId, RuntimeEntry entry) {
        if (entry != null) {
            runtimeStreams.remove(sessionId, entry);
        }
        // Stop hook（PLAN-HOOKS v2 notify-only）：异步审计不改变收尾行为；挂在终态迁移点上，
        // 流式/媒体两链路统一覆盖（幂等：entry 已出表后仅多一次重复审计，无副作用面）
        if (hooks.hasHooks()) {
            java.util.concurrent.CompletableFuture.runAsync(() -> hooks.stopHook(sessionId));
        }
    }

    /** 测试入口：登记一条运行态（媒体/chat 回合占锁语义模拟；包可见）。 */
    RuntimeEntry beginRuntimeStreamForTest(String sessionId, String clientId, String kind) {
        return beginRuntimeStream(sessionId, clientId, kind, "测试消息");
    }

    /**
     * 会话在场心跳（窗口连线计数）：调用即登记/续期本窗口在场，返回该会话 TTL 内
     * 活跃窗口数。clientId 缺失（旧端/异常请求）不登记但仍返回当前计数。
     */
    public Map<String, Object> sessionPresence(String sessionId, String clientId) {
        if (clientId != null && !clientId.isBlank()) {
            sessionPresence.computeIfAbsent(sessionId, k -> new ConcurrentHashMap<>())
                    .put(clientId, System.currentTimeMillis());
        }
        return Map.<String, Object>of("count", presenceCount(sessionId));
    }

    /** 该会话 TTL 内活跃窗口数（读时惰性收割过期条目；空表顺手摘键防泄漏）。 */
    int presenceCount(String sessionId) {
        ConcurrentHashMap<String, Long> windows = sessionPresence.get(sessionId);
        if (windows == null) {
            return 0;
        }
        long now = System.currentTimeMillis();
        windows.values().removeIf(lastSeen -> now - lastSeen > presenceTtlMs);
        if (windows.isEmpty()) {
            sessionPresence.remove(sessionId, windows);
            return 0;
        }
        return windows.size();
    }

    /**
     * TTL 惰性收割：条目超租约无续租（收尾器与看门狗全死的挂死流）→ 强制掐断+出表+放锁。
     * 有收尾器的经其 CAS 释放（detach 先于 release：摘 hub 时锁仍在手，新回合无法插队；
     * 晚到的自然收尾被 release CAS 拦下，不会二次放新流的锁）；无收尾器（前置阶段挂死）
     * 沿用前置叫停看门狗同款手动清理。危险操作确认等待期（confirm 挂起）视为活流不收割。
     * 读取方（activeStreams）顺路执行，不加常驻线程。
     */
    private void reapExpiredRuntime(String sessionId, RuntimeEntry entry) {
        if (System.currentTimeMillis() - entry.lastRenewedAt <= leaseTtlMs) {
            return;
        }
        try {
            if (!confirmService.pendingFor(sessionId).isEmpty()) {
                return;
            }
        } catch (Exception e) {
            // 查询失败按「可能仍有待确认操作」处理：跳过本次收割（宁可晚杀不可错杀）
            log.warn("确认等待状态检查失败，跳过本次收割: sessionId={}", sessionId, e.getMessage());
            return;
        }
        // 幂等收割锁：首次置位成功才继续，并发读取方到此处直接让路
        if (!entry.stoppedAtStamp()) {
            return;
        }
        log.warn("运行态租约到期（无进展超 {}ms，强制收割）: sessionId={} kind={}",
                leaseTtlMs, sessionId, entry.kind);
        endRuntimeStream(sessionId, entry);
        stoppedTurns.put(sessionId, Boolean.TRUE); // 收割窗口内撞锁走 blockedByStopped 排队
        stopSignals.stop(sessionId);
        llmCancellation.cancel(sessionId);
        StreamFinale finale = streamFinishers.remove(sessionId);
        if (finale != null) {
            finale.detach();
            finale.release(top.dddpeter.himate.db.AgentTurnStore.INTERRUPTED, "LEASE_EXPIRED");
            return;
        }
        unlockSession(sessionId);
        StreamHub hub = streamHubs.remove(sessionId);
        if (hub != null) {
            hub.completeAll();
        }
        roundTracker.remove(sessionId);
        registry.unbindEffort(sessionId);
        registry.setCompactionListener(sessionId, null);
        registry.setCurrentTaskSupplier(sessionId, null);
        registry.setFileConfirmNotifier(sessionId, null);
        registry.setShellConfirmNotifier(sessionId, null);
        registry.setPlanConfirmNotifier(sessionId, null);
        hooks.setHookNotifier(sessionId, null);
        clearLlmRetryListener(sessionId);
        confirmService.clearRoundGrant(sessionId);
        registry.setStopCheck(sessionId, null);
        notifyObserverFinal(sessionId, null, "INTERRUPTED", "LEASE_EXPIRED");
    }

    // ======================== 同步聊天 ========================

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

    /**
     * 应用请求显式对话模式（非空时写回会话粘滞）；非法值静默忽略（粘滞值不变）。
     * chat/chatStream 两个入口都要调——粘滞值随后被工具门与 system 注入读取。
     */
    private void applyChatMode(ChatRequest request, String sessionId) {
        if (request.getChatMode() != null && !request.getChatMode().isBlank()) {
            try {
                chatModeService.setMode(sessionId, request.getChatMode());
            } catch (IllegalArgumentException e) {
                log.debug("忽略非法对话模式: {}", request.getChatMode());
            }
        }
    }

    /**
     * 推理强度取值优先级：请求显式值（会话级下拉）→ 全局默认（设置页）→ 不设置。
     *
     * <p>会话级显式选「默认强度」时前端传空串，等同于没选，落到全局默认；
     * 全局默认也为空时返回 null——出口不带 reasoning_effort 参数，走上游自己的默认。
     *
     * <p>模型感知归一（P2-2）：模型名含 deepseek 时按官方口径处理——none 档 OpenAI 格式
     * 不支持（关思考需 extra_body 的 thinking 参数，langchain4j 不透传），降级为不发送
     * 走模型默认；其余档位 DeepSeek 官方自行归一（minimal→low、medium→high），透传即可。
     */
    private String resolveEffort(String requested, top.dddpeter.himate.model.ModelProfile profile) {
        String effort = top.dddpeter.himate.llm.ReasoningEffort.sanitize(requested);
        if (effort == null) {
            effort = top.dddpeter.himate.llm.ReasoningEffort.sanitize(tuningSettings.defaultReasoningEffortOrEmpty());
        }
        return top.dddpeter.himate.llm.ReasoningEffort.forModel(effort,
                profile == null ? null : profile.getModel());
    }

    /** 只读档（ask/plan）下生图请求的统一降级回复。 */
    private ChatResponse mediaDeniedInReadOnly(String sessionId) {
        // 只读档拦截不会进 handleMedia，语义判定的待办就地丢弃——否则残留的「这轮要 ppt」
        // 会串到下一轮的媒体请求上（prompt/主题缓存同源问题）
        discardPendingMedia(sessionId);
        return ChatResponse.text("当前会话处于「" + chatModeService.modeOf(sessionId)
                + "」模式（只答不干），不生成媒体内容。把输入区的对话模式切回「自由执行」后再试。", sessionId);
    }

    /** 丢弃语义判定的媒体待办（未进入 handleMedia 的路径：只读档拦截、叫停等）。 */
    private void discardPendingMedia(String sessionId) {
        pendingMediaKinds.remove(sessionId);
        pendingPptTopics.remove(sessionId);
        pendingImagePrompts.remove(sessionId);
    }

    public ChatResponse chat(ChatRequest request) {
        String sessionId = ensureSession(request.getSessionId());
        request.setSessionId(sessionId);
        AssistantRegistry.CURRENT_SESSION_ID.set(sessionId);
        if (!tryLockSession(sessionId)) {
            AssistantRegistry.CURRENT_SESSION_ID.remove();
            return ChatResponse.error("该会话正在处理上一个请求，请稍候再发送。", sessionId);
        }
        registry.bindEffort(sessionId, resolveEffort(request.getReasoningEffort(), resolveProfile(request).profile()));
        registry.bindForcedSkills(sessionId, sanitizeSkills(request.getSkills()));
        applyChatMode(request, sessionId);
        // 教训观察（PLAN-LESSON-PIPELINE 阶段 1）：入口用户纠正启发（零 LLM 只记不判，误报交确认卡过滤）
        if (lessonRecorder != null) {
            lessonRecorder.maybeRecordUserCorrection(sessionId, request.getMessage(),
                    request.getClientUserMessageId(), request.getClientAssistantId());
        }
        // 停止探针：同步链路同样可能卡在记忆压缩（add 内联执行），叫停时压缩要让路
        registry.setStopCheck(sessionId, () -> stopSignals.isStopped(sessionId));
        try {
            if (isImageRequest(request)) {
                return handleImageChat(request, sessionId);
            }
            // hook 门禁（PLAN-HOOKS）：同步链路与流式同口径
            top.dddpeter.himate.hooks.HookService.PromptGate syncGate =
                    hooks.checkUserPrompt(sessionId, request.getMessage());
            if (syncGate.blocked()) {
                return ChatResponse.error(syncGate.notice(), sessionId);
            }
            if (syncGate.additionalContext() != null && request.getMessage() != null) {
                request.setMessage(request.getMessage() + "\n\n" + syncGate.additionalContext());
            }
            String hookCtx = hooks.sessionStartContext(sessionId);
            if (hookCtx != null && !hookCtx.isBlank() && request.getMessage() != null) {
                request.setMessage(request.getMessage() + "\n\n" + hookCtx);
            }
            Intent intent = classifyIntent(request);
            if (intent == Intent.MEDIA_GENERATION && chatModeService.readOnly(sessionId)) {
                return mediaDeniedInReadOnly(sessionId);
            }
            ChatResponse response = switch (intent) {
                case FILE_QA -> handleFileQa(request, sessionId);
                case RESEARCH -> handleResearch(request, sessionId);
                case MEDIA_GENERATION -> handleMedia(request, sessionId, MediaTrace.NOOP);
                case SIMPLE_CHAT -> handleSimpleChat(request, sessionId);
                // 领券场景走 chat 链路（CouponTools 承接），意图仅遥测口径区分
                case COUPON_CLAIM, COUPON_QUERY -> handleSimpleChat(request, sessionId);
            };
            // 媒体回合补写会话记忆（与流式链路同口径）：媒体不过 LLM，不补写模型下轮看不到本轮生成
            if (intent == Intent.MEDIA_GENERATION && response != null) {
                StringBuilder ai = new StringBuilder(response.getContent() == null ? "" : response.getContent());
                if (response.getFileUrl() != null) {
                    ai.append("\n\n[").append(response.getMediaType() == null ? "媒体" : response.getMediaType())
                            .append("](").append(response.getFileUrl()).append(')');
                }
                registry.appendTurnToMemory(sessionId, request.getMessage(), ai.toString());
            }
            // 同步链路的 plan 存档（PLAN-PLAN-MODE-AUTOSAVE 复评 M1）：流式链路在
            // onCompleteResponse 存档，同步 chat() 此前不存档——API 直调/渠道同步入口
            // 产生的 plan 回合永远不落盘。此处补齐（不广播 SSE：同步链路无观看端）。
            archivePlanQuietly(null, sessionId, response == null ? null : response.getContent());
            return response;
        } finally {
            unlockSession(sessionId);
            AssistantRegistry.CURRENT_SESSION_ID.remove();
            registry.unbindEffort(sessionId);
            registry.unbindForcedSkills(sessionId);
            if (hooks.hasHooks()) {
                java.util.concurrent.CompletableFuture.runAsync(() -> hooks.stopHook(sessionId));
            }
            registry.setStopCheck(sessionId, null);
        }
    }

    /** 用户指定技能数上限（防止一次指定过多把上下文择爆）。 */
    private static final int MAX_FORCED_SKILLS = 5;
    /** 单流插话队列上限（PLAN-MULTI-CLIENT-SESSION R1）：防多端插话无上限积压；第 17 条起拒 TOO_MANY。 */
    private static final int MAX_INTERJECTIONS_PER_STREAM = 16;

    /** 请求里用户指定技能的规范化：trim、去空去重、上限 {@value #MAX_FORCED_SKILLS} 个。 */
    private static java.util.List<String> sanitizeSkills(java.util.List<String> skills) {
        if (skills == null || skills.isEmpty()) {
            return java.util.List.of();
        }
        return skills.stream()
                .filter(s -> s != null && !s.isBlank())
                .map(String::trim)
                .distinct()
                .limit(MAX_FORCED_SKILLS)
                .toList();
    }

    private ChatResponse handleSimpleChat(ChatRequest request, String sessionId) {
        ProfileRef ref = resolveProfile(request);
        HiMateAssistant assistant = registry.syncAssistant(ref.id(), ref.profile(), AssistantRegistry.Family.CHAT);
        String answer;
        try {
            answer = assistant.chat(messageWithTags(request), sessionId);
        } catch (top.dddpeter.himate.llm.ToolLoopAbortedError e) {
            log.warn("工具重复调用死循环熔断终止: {}", e.getMessage());
            return ChatResponse.error("检测到工具重复调用死循环，已强制终止本回合；请换问法重试或检查任务前提。", sessionId);
        } catch (RuntimeException e) {
            if (top.dddpeter.himate.llm.MessageSanitizer.isContextOverflow(e)) {
                return contextOverflowResponse(sessionId, e);
            }
            log.warn("普通对话失败: {}", e.getMessage());
            return ChatResponse.error("对话服务暂时不可用：" + e.getMessage(), sessionId);
        }
        return ChatResponse.text(answer, sessionId);
    }

    private ChatResponse handleResearch(ChatRequest request, String sessionId) {
        ProfileRef ref = resolveProfile(request);
        try {
            String report = registry.syncAssistant(ref.id(), ref.profile(), AssistantRegistry.Family.RESEARCH)
                    .research(messageWithTags(request), sessionId);
            return ChatResponse.text(report, sessionId);
        } catch (top.dddpeter.himate.llm.ToolLoopAbortedError e) {
            log.warn("工具重复调用死循环熔断终止: {}", e.getMessage());
            return ChatResponse.error("检测到工具重复调用死循环，已强制终止调研；已完成进度保留在会话记忆里。", sessionId);
        } catch (RuntimeException e) {
            if (top.dddpeter.himate.llm.MessageSanitizer.isContextOverflow(e)) {
                return contextOverflowResponse(sessionId, e);
            }
            // 工具调用轮次超限等异常：显式返回错误而非 500 堆栈
            log.warn("调研失败: {}", e.getMessage());
            return ChatResponse.error("调研过程中断：" + e.getMessage() + "。请缩小问题范围后重试。", sessionId);
        }
    }

    /** 请求是否携带图片（新 attachments 含 image，或旧单字段 filePath+fileType==image）。 */
    static boolean isImageRequest(ChatRequest request) {
        return !imagePathList(request).isEmpty();
    }

    /** 单请求图片数量上限（与前端 MAX_IMAGES=4 对齐；服务端兜底，防超量多模态请求打爆上游 token）。 */
    static final int MAX_IMAGES_PER_REQUEST = 4;

    /** 请求携带的图片路径列表（新 attachments 优先，旧单附件字段兜底；兼容观看端旧前端与历史重发）。
     *  超过 {@link #MAX_IMAGES_PER_REQUEST} 时截断保留前 N 张并告警（前端已限流，此处是服务端兜底）。 */
    static java.util.List<String> imagePathList(ChatRequest request) {
        java.util.List<String> images = new java.util.ArrayList<>();
        if (request.getAttachments() != null) {
            for (ChatRequest.Attachment a : request.getAttachments()) {
                if (a != null && a.getPath() != null && !a.getPath().isBlank()
                        && "image".equalsIgnoreCase(a.getType())) {
                    images.add(a.getPath());
                }
            }
        }
        if (images.isEmpty() && request.getFilePath() != null && !request.getFilePath().isBlank()
                && "image".equalsIgnoreCase(request.getFileType())) {
            images.add(request.getFilePath());
        }
        if (images.size() > MAX_IMAGES_PER_REQUEST) {
            log.warn("图片附件超限: {} 张，截断保留前 {} 张", images.size(), MAX_IMAGES_PER_REQUEST);
            images = images.subList(0, MAX_IMAGES_PER_REQUEST);
        }
        return images;
    }

    /** 请求携带的文档附件（attachments 里非 image 的项；旧单字段兜底）。 */
    static java.util.List<ChatRequest.Attachment> docAttachments(ChatRequest request) {
        java.util.List<ChatRequest.Attachment> docs = new java.util.ArrayList<>();
        if (request.getAttachments() != null) {
            for (ChatRequest.Attachment a : request.getAttachments()) {
                if (a != null && a.getPath() != null && !a.getPath().isBlank()
                        && !"image".equalsIgnoreCase(a.getType())) {
                    docs.add(a);
                }
            }
        }
        if (docs.isEmpty() && request.getFilePath() != null && !request.getFilePath().isBlank()
                && !"image".equalsIgnoreCase(String.valueOf(request.getFileType()))) {
            ChatRequest.Attachment legacy = new ChatRequest.Attachment();
            legacy.setName(null);
            legacy.setPath(request.getFilePath());
            legacy.setType(request.getFileType());
            docs.add(legacy);
        }
        return docs;
    }

    /**
     * 构建图片链路 UserMessage：按档案的 visionPassthrough 开关二选一。
     *
     * <p><b>关闭（默认）</b>：图片以 {@code [image:/abs/path]} 路径标签进文本
     * （{@link #appendAttachmentTags}）。图片字节不走文本通道——工具结果仅纯文本，
     * base64 按文本计价必爆窗（2026-12-12 双网关对照探针：同一张 601KB 照片，
     * agnes 计 62.7 万 token 超窗拒绝）。{@code ImageTools.loadImage} 用视觉模型读图、
     * 只把文字描述回给模型，图片字节不进工具结果。
     *
     * <p><b>开启（visionPassthrough）</b>：图片以 {@code ImageContent} 直注
     * （规范 image_url multipart），vision 计价正常网关按像素收费（书生实测
     * 1024 token/百万像素，模型真看图）。按文本计价的网关（agnes）严禁开启，
     * 否则一张照片即超窗且 UserMessage 不可折叠、会话永久砖死。
     *
     * <p>非图附件（PDF/Word/CSV/音频/视频等）两条路线都走路径标签
     * {@code [file:/...]} / {@code [audio:/...]} / {@code [video:/...]}，
     * 模型按需调 readFile / grep / parseDocument 等工具处理（picoclaw 实证）。
     *
     * <p>DOCQA 链路独立走 {@code answerAboutDocument} 分流，不经过这里。
     */
    private dev.langchain4j.data.message.UserMessage buildMultimodalMessage(
            ChatRequest request, ModelProfile profile) {
        String text = request.getMessage() == null || request.getMessage().isBlank()
                ? "请描述这张图片的内容。" : request.getMessage();
        if (profile == null || !profile.visionPassthroughEnabled()) {
            return dev.langchain4j.data.message.UserMessage.from(appendAttachmentTags(text, request));
        }
        // path 标签与 image part 并存：evictImageParts 回收 base64 后，TextContent 里的
        // [image:path] 仍在，模型可凭 path 调 loadImage 重新查看（base64 不再跨轮重放）
        StringBuilder tagged = new StringBuilder(text);
        java.util.List<dev.langchain4j.data.message.Content> contents = new ArrayList<>();
        for (ChatRequest.Attachment a : allAttachments(request)) {
            if (a == null || AttachmentType.of(a.getType()) != AttachmentType.IMAGE) {
                continue;
            }
            java.nio.file.Path safe = safeFilePath(a.getPath());
            tagged.append("\n[image:").append(safe.toAbsolutePath()).append("]");
            contents.add(imageContentOf(safe));
        }
        contents.add(0, dev.langchain4j.data.message.TextContent.from(tagged.toString()));
        return dev.langchain4j.data.message.UserMessage.builder().contents(contents).build();
    }

    /**
     * 给一段用户文本追加附件路径标签：按 type 分 image/file/audio/video 注入。
     * 非图附件不再后端自动 parseDocument 注入文本，改为模型按需调工具。
     *
     * <p>安全校验走 {@link #safeFilePath}（路径穿越 + 存储根目录 + 文件可读）。
     */
    String appendAttachmentTags(String text, ChatRequest request) {
        StringBuilder sb = new StringBuilder(text);
        java.util.List<ChatRequest.Attachment> all = allAttachments(request);
        for (ChatRequest.Attachment a : all) {
            if (a == null || a.getPath() == null || a.getPath().isBlank()) {
                continue;
            }
            java.nio.file.Path safe = safeFilePath(a.getPath());
            String label = switch (AttachmentType.of(a.getType())) {
                case IMAGE -> "image";
                case AUDIO -> "audio";
                case VIDEO -> "video";
                default -> "file";
            };
            sb.append("\n[").append(label).append(":").append(safe.toAbsolutePath()).append("]");
        }
        return sb.toString();
    }

    /** 把 ChatRequest.message 兜底 null 为空串后追加附件路径标签（给 chat/research 链路复用）。 */
    private String messageWithTags(ChatRequest request) {
        String text = request.getMessage() == null ? "" : request.getMessage();
        return appendAttachmentTags(text, request);
    }

    /** 统一收附件：attachments 优先，旧单字段 filePath/fileType 兜底。 */
    private static java.util.List<ChatRequest.Attachment> allAttachments(ChatRequest request) {
        java.util.List<ChatRequest.Attachment> all = new java.util.ArrayList<>();
        if (request.getAttachments() != null) {
            for (ChatRequest.Attachment a : request.getAttachments()) {
                if (a != null && a.getPath() != null && !a.getPath().isBlank()) {
                    all.add(a);
                }
            }
        }
        if (all.isEmpty() && request.getFilePath() != null && !request.getFilePath().isBlank()) {
            ChatRequest.Attachment legacy = new ChatRequest.Attachment();
            legacy.setName(null);
            legacy.setPath(request.getFilePath());
            legacy.setType(request.getFileType());
            all.add(legacy);
        }
        return all;
    }

    /** 附件分类常量：ChannelInboundDispatcher 写入 ChatRequest.Attachment.type 固定用这些值。 */
    enum AttachmentType {
        IMAGE, AUDIO, VIDEO, FILE;

        static AttachmentType of(String type) {
            if (type == null || type.isBlank()) {
                return FILE;
            }
            String t = type.toLowerCase();
            if (t.equals("image")) {
                return IMAGE;
            }
            if (t.equals("audio")) {
                return AUDIO;
            }
            if (t.equals("video")) {
                return VIDEO;
            }
            // 旧前端 / 历史重发可能传扩展名（pdf/docx/mp3），按扩展名特征归类
            if (isAudioExt(t)) {
                return AUDIO;
            }
            if (isVideoExt(t)) {
                return VIDEO;
            }
            if (isImageExt(t)) {
                return IMAGE;
            }
            return FILE;
        }

        private static boolean isImageExt(String ext) {
            return ext.equals("png") || ext.equals("jpg") || ext.equals("jpeg") || ext.equals("gif")
                    || ext.equals("webp") || ext.equals("bmp") || ext.equals("ico") || ext.equals("heic");
        }

        private static boolean isAudioExt(String ext) {
            return ext.equals("mp3") || ext.equals("ogg") || ext.equals("wav") || ext.equals("flac")
                    || ext.equals("m4a") || ext.equals("aac") || ext.equals("wma");
        }

        private static boolean isVideoExt(String ext) {
            return ext.equals("mp4") || ext.equals("mov") || ext.equals("avi") || ext.equals("mkv")
                    || ext.equals("webm") || ext.equals("flv") || ext.equals("wmv") || ext.equals("m4v");
        }
    }

    /**
     * 图片理解（非流式）：把图片与文字拼成多模态 {@link dev.langchain4j.data.message.UserMessage}。
     *
     * <p>不做 OCR 文本化，直接交给支持视觉的模型；模型不支持时上游报错，这里转成可读提示。
     * 图片路径经 fileStorageService 归一化并校验落在存储根目录内（防路径穿越）。
     */
    private ChatResponse handleImageChat(ChatRequest request, String sessionId) {
        ProfileRef ref = resolveProfile(request);
        dev.langchain4j.data.message.UserMessage um;
        try {
            um = buildMultimodalMessage(request, ref.profile());
        } catch (IllegalArgumentException e) {
            return ChatResponse.text(e.getMessage(), sessionId);
        }
        try {
            String answer = registry.syncAssistant(ref.id(), ref.profile(), AssistantRegistry.Family.CHAT)
                    .chatWithImage(um.contents(), sessionId);
            return ChatResponse.text(answer, sessionId);
        } catch (RuntimeException e) {
            if (top.dddpeter.himate.llm.MessageSanitizer.isContextOverflow(e)) {
                return contextOverflowResponse(sessionId, e);
            }
            log.warn("图片理解失败: {}", e.getMessage());
            return ChatResponse.error("图片理解失败：" + describeVisionError(e), sessionId);
        }
    }

    /**
     * 同步链路（飞书/接口直调，无 SSE 自动续跑）的上下文超限收口：给会话记忆置强制压缩信号，
     * 下一次请求的 add 会先折叠/降级再调模型；本回合已无法无痕重发（用户消息已入记忆，
     * 重调会重复追加），如实提示用户重发一次。
     */
    private ChatResponse contextOverflowResponse(String sessionId, RuntimeException e) {
        log.warn("同步链路上下文超限: sessionId={} msg={}", sessionId,
                e.getMessage() == null ? e.getClass().getSimpleName()
                        : e.getMessage().substring(0, Math.min(300, e.getMessage().length())));
        registry.markContextOverflow(sessionId);
        return ChatResponse.error("上下文超出模型窗口，已安排压缩会话记忆；请重发刚才的问题（或新开会话）。",
                sessionId);
    }

    /** 解析附件文件绝对路径，校验必须落在存储根目录内（防 ../../etc/passwd 穿越）。 */
    private java.nio.file.Path safeFilePath(String fileName) {
        java.nio.file.Path resolved = fileStorageService.resolve(fileName).toAbsolutePath().normalize();
        String root = fileStorageService.getRootPath();
        java.nio.file.Path rootPath = java.nio.file.Path.of(root).toAbsolutePath().normalize();
        if (!resolved.startsWith(rootPath)) {
            log.warn("附件路径穿越拦截: file={} resolved={} root={}", fileName, resolved, rootPath);
            throw new IllegalArgumentException("附件路径不合法");
        }
        if (!java.nio.file.Files.isReadable(resolved)) {
            throw new IllegalArgumentException("附件文件不存在或不可读，请重新上传");
        }
        return resolved;
    }

    /** 把上游的多模态报错转成用户能看懂的一句话。 */
    private static String describeVisionError(RuntimeException e) {
        String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        String lower = msg.toLowerCase();
        if (lower.contains("image") || lower.contains("vision") || lower.contains("multimodal")
                || lower.contains("content") || lower.contains("不支持")) {
            return "当前模型可能不支持图片输入，请在「设置 → 模型」换用支持视觉的模型后重试（"
                    + msg.substring(0, Math.min(120, msg.length())) + "）";
        }
        return msg;
    }

    /**
     * 把本地图片读成 {@code ImageContent}（字节 + MIME）。
     *
     * <p>不用 URL 形式：file:// 不被上游接受，走字节最稳。
     * <p><b>MIME 按 magic bytes 嗅探</b>（AttachmentMime.sniff），不再按文件名扩展名猜——
     * 文件名可伪造、缺失或错误；嗅探不到才回退文件名推断。
     * <p>不再按 chars 估算截断——真实用量锚点 + 占位降级 + provider overflow 接管爆窗兜底
     * （同删除 OutboundBudgetTrimmer 口径：估算不可信，半截 base64 是错误封装）。
     */
    private static dev.langchain4j.data.message.ImageContent imageContentOf(java.nio.file.Path path) {
        return top.dddpeter.himate.tools.ImageScale.imageContentOf(path);
    }


    private ChatResponse handleFileQa(ChatRequest request, String sessionId) {
        // 多文档：attachments 全部解析文本拼接；旧单附件请求（无 attachments）走现有单文档逻辑
        java.util.List<ChatRequest.Attachment> docs = docAttachments(request);
        StringBuilder combined = new StringBuilder();
        for (ChatRequest.Attachment doc : docs) {
            String parsed;
            try {
                parsed = documentTools.parseDocument(doc.getPath(), doc.getType());
            } catch (Exception e) {
                return ChatResponse.text("文件解析失败: " + e.getMessage(), sessionId);
            }
            if (docs.size() > 1) {
                combined.append("【文档：").append(doc.getName() == null ? doc.getPath() : doc.getName()).append("】\n");
            }
            combined.append(parsed);
            if (docs.size() > 1) {
                combined.append("\n\n");
            }
        }
        String text = combined.toString();
        // 文件问答也接入会话记忆，支持多轮追问
        ProfileRef ref = resolveProfile(request);
        // 只传文件不打字时给默认问题，避免空 user 消息被严格网关拒绝（图片链路同款兜底）
        String question = request.getMessage() == null || request.getMessage().isBlank()
                ? "请总结这篇文档的核心内容。" : request.getMessage();
        String answer;
        try {
            answer = registry.syncAssistant(ref.id(), ref.profile(), AssistantRegistry.Family.DOCQA)
                    .answerAboutDocument(text, question);
        } catch (RuntimeException e) {
            log.warn("文档问答失败: {}", e.getMessage());
            return ChatResponse.error("文档问答失败：" + e.getMessage(), sessionId);
        }
        return ChatResponse.text(answer, sessionId);
    }

    /**
     * 媒体生成过程透出：把「润色提示词 / 生成媒体」步骤以 tool_call/tool_result 事件发给前端，
     * 复用思考过程（ToolTrace）UI 展示实际采用的提示词、输出与耗时。同步链路传 {@link MediaTrace.NOOP}。
     */
    interface MediaTrace {
        /** 步骤开始：inputJson 为工具入参 JSON（前端按 key 提取人话摘要）。 */
        void start(String tool, String inputJson);

        /** 步骤结束：output 为结果（润色后提示词/资源 URL/失败文案），durationMs 为执行耗时。 */
        void end(String tool, String output, Long durationMs);

        /** 同步链路空实现。 */
        MediaTrace NOOP = new MediaTrace() {
            @Override
            public void start(String tool, String inputJson) {
            }

            @Override
            public void end(String tool, String output, Long durationMs) {
            }
        };
    }

    /** SSE 媒体过程透出：每步生成独立 tool id，end 按工具名配对回填（媒体链路步骤串行，同名不嵌套）。 */
    private MediaTrace sseMediaTrace(String sessionId, SseEmitter emitter) {
        return new MediaTrace() {
            private final Map<String, String> ids = new java.util.HashMap<>();

            @Override
            public void start(String tool, String inputJson) {
                renewRuntimeStream(sessionId); // 媒体步骤即进展（TTL 续租）
                String id = UUID.randomUUID().toString();
                ids.put(tool, id);
                try {
                    emitter.send(SseEvent.toolCall(id, tool, inputJson));
                } catch (Exception ignored) {
                }
            }

            @Override
            public void end(String tool, String output, Long durationMs) {
                renewRuntimeStream(sessionId);
                String id = ids.get(tool);
                if (id == null) {
                    return;
                }
                try {
                    emitter.send(SseEvent.toolResult(id, tool, output, durationMs));
                } catch (Exception ignored) {
                }
            }
        };
    }

    /** 工具入参 JSON（fastjson2 序列化，与 SSE 载荷同一套）。 */
    private static String toolInput(Object input) {
        return com.alibaba.fastjson2.JSON.toJSONString(input);
    }

    /** 文档解析工具事件的入参：单文档给 path/fileType，多文档给清单。 */
    private static Map<String, Object> docToolInput(java.util.List<ChatRequest.Attachment> docs) {
        if (docs.size() == 1) {
            ChatRequest.Attachment d = docs.get(0);
            return Map.of("path", String.valueOf(d.getPath()), "fileType", String.valueOf(d.getType()));
        }
        java.util.List<Map<String, Object>> list = new java.util.ArrayList<>();
        for (ChatRequest.Attachment d : docs) {
            list.add(Map.of("path", String.valueOf(d.getPath()), "fileType", String.valueOf(d.getType())));
        }
        return Map.of("documents", list);
    }

    /** 多文档解析文本拼接（单份失败即抛出，由调用方降级为可见错误）。 */
    private String concatParsedDocuments(java.util.List<ChatRequest.Attachment> docs) {
        StringBuilder sb = new StringBuilder();
        for (ChatRequest.Attachment d : docs) {
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append(documentTools.parseDocument(d.getPath(), d.getType()));
        }
        return sb.toString();
    }

    /** 带透出的媒体生成：start → 执行 → end（输出=资源 URL 或失败文案，耗时如实回填）。 */
    private MediaResult tracedGenerate(MediaTrace trace, String tool, Map<String, Object> input,
            java.util.function.Supplier<MediaResult> action) {
        long start = System.currentTimeMillis();
        trace.start(tool, toolInput(input));
        MediaResult r = action.get();
        String out = r.success() && r.location() != null
                ? r.location()
                : "【失败】" + (r.errorMessage() == null ? tool : r.errorMessage());
        trace.end(tool, out, System.currentTimeMillis() - start);
        return r;
    }

    /**
     * 生图提示词润色：规则路径的原话描述太干瘪，先经 LLM 补全细节（≤500 字钳制，
     * 围栏输出视为不合规）。失败/空输出降级原描述；trace 如实透出实际采用的描述。
     */
    private String polishImagePrompt(MediaTrace trace, String desc) {
        long start = System.currentTimeMillis();
        trace.start("polishPrompt", toolInput(Map.of("request", desc)));
        String polished;
        try {
            polished = getClassifier().polishPrompt(desc);
            polished = polished == null ? "" : polished.trim();
            if (polished.startsWith("```")) {
                polished = "";
            }
            // 契约守门：润色器输出「澄清提问」而非画面描述（如反问系统组成/技术栈）——
            // 整段问句喂给文生图只会产出废图。视为不合规，降级用用户原话。
            if (looksLikeClarification(polished)) {
                log.warn("生图提示词润色输出疑似澄清提问，降级用原始描述");
                polished = "";
            }
            if (polished.length() > 500) {
                polished = polished.substring(0, 500);
            }
        } catch (Exception e) {
            log.warn("生图提示词润色失败，使用原始描述: {}", e.getMessage());
            polished = "";
        }
        String adopted = polished.isBlank() ? desc : polished;
        trace.end("polishPrompt", adopted, System.currentTimeMillis() - start);
        return adopted;
    }

    /** 润色输出澄清特征词：命中说明润色 LLM 违反「输出纯描述」契约（包内可见供单测）。 */
    private static final List<String> PROMPT_CLARIFY_KEYS = List.of(
            "请提供", "请描述", "请补充", "请说明", "请告诉", "需要了解", "需要哪些",
            "哪些信息", "哪些内容", "可以先", "请先", "我很乐意");

    /** 疑似澄清提问判定：特征词命中，或含问号（正经生图描述不会向用户提问）。 */
    static boolean looksLikeClarification(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        return containsAny(text, PROMPT_CLARIFY_KEYS) || text.contains("？") || text.contains("?");
    }

    /** 媒体子类型：判定由语义分类器给出（见 {@link IntentClassifier}），规则关键词只作兜底。 */
    enum MediaKind { IMAGE, TTS, PPT }

    /**
     * 媒体子类型分流（包内可见供单测）：语义判定结果优先，无判定时按关键词兜底。
     *
     * <p>为什么必须显式传：旧实现 handleMedia 内部只按关键词二次分流，LLM 判成 ppt 但
     * 消息里没有「ppt」字样的请求（「把这份材料整理成十分钟能讲完的东西」）会掉进
     * 「请明确你要生成的媒体类型」——语义判定白判了，用户还得再猜一遍系统口径。
     */
    static MediaKind resolveMediaKind(String msg, MediaKind announced, boolean hasImageContext) {
        if (announced != null) {
            return announced;
        }
        String prose = stripCodeContent(msg);
        if (hasImageContext || containsAny(prose, IMAGE_KEYS)) {
            return MediaKind.IMAGE;
        }
        if (containsAny(prose, SPEECH_KEYS)) {
            return MediaKind.TTS;
        }
        if (containsAny(prose, PPT_KEYS) && !isNegatedMediaRequest(prose, PPT_KEYS)) {
            return MediaKind.PPT;
        }
        return null;
    }

    private ChatResponse handleMedia(ChatRequest request, String sessionId, MediaTrace trace) {
        String msg = request.getMessage();
        String desc = msg == null ? "" : msg;
        // 语义判定（分类器给的子类型）优先，关键词兜底；null=三种都不是
        MediaKind announced = pendingMediaKinds.remove(sessionId);
        MediaKind kind = resolveMediaKind(msg, announced,
                imageSticky.containsKey(sessionId) || pendingImagePrompts.containsKey(sessionId));
        if (kind == MediaKind.IMAGE) {
            // 否定否决（零成本最后一道）：语义分类器也可能被「不要画图」带偏，
            // 走到这里再拦一次——明确拒绝远好于烧一张没人要的图
            if (isNegatedMediaRequest(stripCodeContent(desc), IMAGE_KEYS)) {
                log.info("[trace] media=image 否定语境拒生成 sessionId={}", sessionId);
                return ChatResponse.text("好的，这次不生成图片。需要我帮你查或分析什么，直接说。", sessionId);
            }
            // 读取即过期清理（原 containsKey 命中过期条目后会走"粘滞拼接"分支，把新描述
            // 拼到 5 分钟前的旧 prompt 上生成错图）——过期口径统一收敛到 recentImageSticky
            ImageSticky sticky = recentImageSticky(sessionId);
            // 优先级：LLM 融合描述 > 粘滞拼接 > 原始消息；前两级已是完整描述则跳过润色，
            // 只有原话直通时补一次 LLM 润色（短句生图模型吃不到细节，前端也才有"生成的提示词"可展示）
            String pending = pendingImagePrompts.remove(sessionId);
            boolean fused = sticky != null && !containsAny(msg, IMAGE_KEYS);
            String fullDesc = pending != null ? pending
                    : (fused ? sticky.prompt() + "，" + desc : desc);
            if (desc.isBlank() && fullDesc.isBlank()) {
                return ChatResponse.text("请描述你想生成的图片内容。", sessionId);
            }
            boolean polished = pending == null && !fused;
            if (polished) {
                fullDesc = polishImagePrompt(trace, fullDesc);
            }
            // 润色后冻结最终描述：fullDesc 已被重赋值不再是事实最终变量，lambda 无法直接捕获
            final String descForGen = fullDesc;
            Map<String, Object> genInput = new java.util.LinkedHashMap<>();
            genInput.put("description", fullDesc);
            genInput.put("style", "realistic");
            String size = MediaTools.resolveSize(fullDesc);
            if (size != null) {
                genInput.put("size", size);
            }
            MediaResult r = tracedGenerate(trace, "generateImage", genInput,
                    () -> mediaTools.generateImageFile(descForGen, "realistic", size));
            log.info("[trace] media=image sessionId={} descLen={} polished={} success={} providerErr={}",
                    sessionId, fullDesc.length(), polished, r.success(), r.errorMessage());
            if (r.success()) {
                imageSticky.put(sessionId, new ImageSticky(fullDesc, System.currentTimeMillis()));
            }
            return mediaResponse(sessionId, r, "已为你生成图片", "图片生成失败");
        }
        if (kind == MediaKind.TTS) {
            // 否定否决（同 image）：讨论语音技术 ≠ 要合成语音
            if (isNegatedMediaRequest(stripCodeContent(desc), SPEECH_KEYS)) {
                log.info("[trace] media=tts 否定语境拒生成 sessionId={}", sessionId);
                return ChatResponse.text("好的，这次不做语音。需要我帮你查或分析什么，直接说。", sessionId);
            }
            return mediaResponse(sessionId, tracedGenerate(trace, "textToSpeech",
                    Map.of("text", desc, "voiceType", "female"),
                    () -> mediaTools.generateSpeechFile(desc, "female")), "已为你生成语音", "语音生成失败");
        }
        if (kind == MediaKind.PPT) {
            // 否定否决（零成本最后一道）：语义分类器也可能被「不要生成ppt」带偏，
            // 走到这里再拦一次——明确拒绝远好于生成一份没人要的演示文稿（2026-12-11 事故回归）
            if (isNegatedMediaRequest(stripCodeContent(desc), PPT_KEYS)) {
                log.info("[trace] media=ppt 否定语境拒生成 sessionId={}", sessionId);
                return ChatResponse.text("好的，这次不做 PPT。需要我帮你查或分析什么，直接说。", sessionId);
            }
            // 主题来源优先级：分类器判定时顺带产出的主题 > 单独提炼 > 原话。
            // 分类器看过【最近对话】上下文，提炼质量最高，且省一次 LLM 调用
            String classifiedTopic = pendingPptTopics.remove(sessionId);
            String adoptedTopic;
            if (classifiedTopic != null && !classifiedTopic.isBlank()) {
                adoptedTopic = classifiedTopic.trim();
                log.info("[trace] media=ppt topicFromClassifier=true topicLen={}", adoptedTopic.length());
            } else {
                // 兜底提炼：原话当主题会把指令尾巴写进标题（「帮我做份 AI 趋势的 PPT」→
                // 标题含"帮我做份"）；提取失败/空输出降级原话（保底能生成）
                long topicStart = System.currentTimeMillis();
                trace.start("extractTopic", toolInput(Map.of("request", desc)));
                String topic;
                try {
                    topic = getClassifier().extractPptTopic(desc);
                    topic = topic == null ? "" : topic.trim();
                    if (topic.startsWith("```")) {
                        topic = "";
                    }
                } catch (Exception e) {
                    log.warn("PPT 主题提取失败，使用原始描述: {}", e.getMessage());
                    topic = "";
                }
                adoptedTopic = topic.isBlank() ? desc : topic;
                trace.end("extractTopic", adoptedTopic, System.currentTimeMillis() - topicStart);
                log.info("[trace] media=ppt topicFromClassifier=false topicLen={}", adoptedTopic.length());
            }
            final String topicForGen = adoptedTopic;
            return mediaResponse(sessionId, tracedGenerate(trace, "generatePpt",
                    Map.of("topic", adoptedTopic),
                    () -> mediaTools.generatePptFile(topicForGen)), "已为你生成 PPT", "PPT 生成失败");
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

    /**
     * 渠道流式回合入口（PLAN-FEISHU-STREAMING-CARD §3.3）：与 {@link #chatStream} 完全同管线，
     * 仅以 {@link DiscardingSseEmitter} 吸收 SSE 输出、并注册 observer 承接结构化事件。
     *
     * <p>终态契约：所有路径恰好一次 {@link StreamCardObserver#onFinal}（同步分支在本次调用内
     * 同步回调；流式接管路径在 TokenStream 回调线程回调；busy 立即回调）——observer 的 onFinal
     * 自行异步收尾（封卡等），本方法不阻塞等待。
     */
    public void chatStreamObserved(ChatRequest request, StreamCardObserver observer, String clientId) {
        String sessionId = ensureSession(request.getSessionId());
        request.setSessionId(sessionId);
        streamObservers.put(sessionId, observer);
        try {
            chatStream(request, new DiscardingSseEmitter(), clientId);
        } catch (RuntimeException e) {
            log.error("渠道流式回合同步异常兜底: sessionId={}", sessionId, e);
            notifyObserverFinal(sessionId, null, "INTERNAL", String.valueOf(e.getMessage()));
        }
    }

    /** 观察者事件旁路：未注册时零开销（本地 SSE 回合照常）。回调异常吞掉记日志（铁律：不炸流）。 */
    private void notifyObserver(String sessionId, java.util.function.Consumer<StreamCardObserver> action) {
        StreamCardObserver obs = streamObservers.get(sessionId);
        if (obs == null) {
            return;
        }
        try {
            action.accept(obs);
        } catch (Exception e) {
            log.warn("流式观察者回调异常（忽略）: sessionId={} {}", sessionId, e.getMessage(), e);
        }
    }

    /** 渠道插话上卡：旧卡面板推「已插话」标记行（对齐桌面气泡插话标记；未注册观察者时静默）。 */
    public void notifyObserverInterjection(String sessionId, String text) {
        notifyObserver(sessionId, o -> o.onInterjection(text));
    }

    /** 观察者终态统一出口：onFinal → 摘除（幂等；并发终态竞态由实现方 done 双守卫兜住，先到者封卡）。 */
    private void notifyObserverFinal(String sessionId, String fullText, String errorCode, String errorMessage) {
        StreamCardObserver obs = streamObservers.remove(sessionId);
        if (obs == null) {
            return;
        }
        try {
            obs.onFinal(fullText, errorCode, errorMessage);
        } catch (Exception e) {
            log.warn("流式观察者终态回调异常: sessionId={} {}", sessionId, e.getMessage());
        }
    }

    public void chatStream(ChatRequest request, SseEmitter emitter, String clientId) {
        String sessionId = ensureSession(request.getSessionId());
        request.setSessionId(sessionId);
        AssistantRegistry.CURRENT_SESSION_ID.set(sessionId);
        if (!tryLockSession(sessionId)) {
            AssistantRegistry.CURRENT_SESSION_ID.remove();
            // 同会话已有流在运行：不报错，把本窗口接入为观看者（多开窗口同步观看流式输出）；
            // join=false 表示 hub 恰好已收尾（自然结束进行中）——落到 SESSION_BUSY 兜底
        StreamHub hub = streamHubs.get(sessionId);
        if (hub != null && hub.join(emitter)) {
            // 渠道观察者：本地流占锁 → 渠道消息按忙收口（静默观看对渠道无意义）
            notifyObserverFinal(sessionId, null, "SESSION_BUSY", "该会话正在处理上一个请求，请稍候再发送。");
            return;
        }
        try {
            // blockedByStopped：挡路的是用户叫停后的余热（聊天幽灵 hub / 媒体弃用标记）——
            // 前端据此自动排队等收尾后重发，而不是弹手动重试错误卡
            // 2026-12-08 事故教训：此路径原本零日志，前端重发风暴在服务端完全不可见
            boolean blockedByStopped = (hub != null && hub.isUserStopped()) || stoppedTurns.containsKey(sessionId);
            log.info("会话忙，拒入返回 SESSION_BUSY（blockedByStopped={}，前端自动排队重发）: sessionId={}",
                    blockedByStopped, sessionId);
            emitter.send(SseEvent.error("该会话正在处理上一个请求，请稍候再发送。", "SESSION_BUSY", null,
                    Map.of("blockedByStopped", blockedByStopped)));
            emitter.send(SseEvent.done(sessionId));
            emitter.complete();
        } catch (Exception ignored) {}
        notifyObserverFinal(sessionId, null, "SESSION_BUSY", "该会话正在处理上一个请求，请稍候再发送。");
        return;
        }
        // 拿锁即清停止标记：上一轮余热的废弃窗口已结束（或被本流顶替），后续撞锁不再误判 blockedByStopped。
        // 同点清残留停止信号（评审 P0-2）：纯文本回合被停止时无工具边界可命中，信号会滞留到
        // 下一回合误杀其首个工具——开工晚于置位即属上一回合残留，clearIfFresh 直接清除；
        // 若用户在置位后、拿锁前再次叫停新流，cancelStream 会重新置位更晚时刻，不受影响
        stoppedTurns.remove(sessionId);
        stopSignals.clearIfFresh(sessionId, System.currentTimeMillis());
        // 前端续跑抢占门禁（PLAN-SUBAGENT-MVP P2-1 阶段 B）：前端带 autoResumeSegment 进来时
        // 代它抢占上一回合的续跑权——抢不到说明后端兜底已排（前端离线期间），本次作罢；
        // 抢到则后端定时器到期抢不到自动作废。先到先得，不靠 3s 延迟窗口。
        if (autoResumeGateApplies(INTERNAL_AUTO_RESUME.get(), request.getAutoResumeSegment())) {
            // 优先用前端回传的精确回合锚；缺失时回退「最近终态回合」定位（兼容旧前端）
            String prevTurnId = request.getAutoResumeTurnId() != null && !request.getAutoResumeTurnId().isBlank()
                    ? request.getAutoResumeTurnId()
                    : turnStore.latestTerminalTurnId(sessionId);
            // 回合锚必须属于本会话——防跨会话抢别人的续跑权
            if (prevTurnId != null && !turnStore.turnBelongsToSession(sessionId, prevTurnId)) {
                prevTurnId = null;
            }
            if (prevTurnId != null && !turnStore.claimAutoResume(prevTurnId)) {
                log.info("前端续跑被后端兜底抢先，本次作罢: sessionId={} prevTurnId={}", sessionId, prevTurnId);
                unlockSession(sessionId);
                AssistantRegistry.CURRENT_SESSION_ID.remove();
                try {
                    emitter.send(SseEvent.error("该回合已由后台自动续跑接管，无需重复发送。", "AUTO_RESUME_CLAIMED",
                            null, Map.of("autoResume", false)));
                    emitter.send(SseEvent.done(sessionId));
                    emitter.complete();
                } catch (Exception ignored) {}
                notifyObserverFinal(sessionId, null, "AUTO_RESUME_CLAIMED", "该回合已由后台自动续跑接管。");
                return;
            }
        }
        // 停止探针：压缩同步跑在本回合线程上（add 内联），叫停时压缩据此让路；流收尾/同步路径解除。
        // 必须在 doChatStream（可能卡在压缩）之前挂上——收尾器登记前的窗口正是看门狗盲区
        registry.setStopCheck(sessionId, () -> stopSignals.isStopped(sessionId));
        boolean lockDelegatedToStream = false;
        // 推理强度/指定技能走会话键表（线程无关）：流式第 2+ 轮请求构建在 HTTP 回调线程上，
        // ThreadLocal 在那里不可见（曾导致多轮对话强度与技能注入静默失效）；流收尾器解除绑定
        registry.bindEffort(sessionId, resolveEffort(request.getReasoningEffort(), resolveProfile(request).profile()));
        var forcedSkills = sanitizeSkills(request.getSkills());
        registry.bindForcedSkills(sessionId, forcedSkills);
        applyChatMode(request, sessionId);
        // 教训观察（PLAN-LESSON-PIPELINE 阶段 1）：入口用户纠正启发（零 LLM 只记不判；
        // chatStreamObserved 委托本方法，渠道消息钩子随此覆盖）
        if (lessonRecorder != null) {
            lessonRecorder.maybeRecordUserCorrection(sessionId, request.getMessage(),
                    request.getClientUserMessageId(), request.getClientAssistantId());
        }
        try {
            // 用户指定技能先推 skill 事件（发起端气泡渲染技能卡；观看端经用户消息的 skills 字段同步）
            if (!forcedSkills.isEmpty()) {
                try {
                    emitter.send(SseEvent.skill(forcedSkills));
                } catch (Exception ignored) {}
            }
            lockDelegatedToStream = doChatStream(request, emitter, sessionId, clientId);
        } finally {
            // 异步流式路径把锁移交给 TokenStream 回调释放（流结束才解锁，多窗口同会话在流式期间正确互斥）；
            // 同步完成的路径（媒体/文档/降级/异常）在此兜底释放。移交后重复释放是幂等的
            if (!lockDelegatedToStream) {
                unlockSession(sessionId);
                registry.unbindEffort(sessionId);
                registry.unbindForcedSkills(sessionId);
                registry.setStopCheck(sessionId, null);
            }
            // 入口线程的 ThreadLocal 即用即清：委托后请求构建已完毕（流内各轮读会话键表），
            // 回调线程上的 remove 清不到这里，残留值会驻留在池化线程上
            AssistantRegistry.CURRENT_SESSION_ID.remove();
            // armedSession 同点兜底清理（评审黄档）：请求构建中途抛异常（工具装配/记忆等）时
            // armCurrent 已置位但 HttpClient 入口没机会消费——残留值驻留池化线程，被后续无关
            // 调用的 wrap() 消费会把别的会话的流登记到陈旧会话名下，cancelStream 杀错流
            llmCancellation.consumeArmed();
        }
    }

    /**
     * 插话 owner 判定（PLAN-MULTI-CLIENT-SESSION R1，纯函数便于单测）：
     * 双方都声明了 clientId 且不一致 → NOT_OWNER；owner 或 caller 任一为空（无头旧端）→ 放行。
     */
    static String interjectOwnerError(String hubOwnerId, String callerClientId) {
        String owner = hubOwnerId == null ? "" : hubOwnerId.trim();
        String caller = callerClientId == null ? "" : callerClientId.trim();
        if (!owner.isBlank() && !caller.isBlank() && !owner.equals(caller)) {
            return "NOT_OWNER";
        }
        return null;
    }

    /**
     * 内部续跑标记（ThreadLocal）：后端兜底派发的续跑已持有上一回合的抢占权，再走门禁会被自己拒。
     * 只由服务端设置，前端请求无法伪造（不进 ChatRequest 字段）。
     */
    private static final ThreadLocal<Boolean> INTERNAL_AUTO_RESUME = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /**
     * 前端续跑抢占门禁是否生效（PLAN-SUBAGENT-MVP P2-1 阶段 B）：仅「外部请求且带续跑段号」
     * 需要门禁——后端自己的续跑已持权，走门禁会被自己拒；非续跑请求（段号为空/0）不涉及互斥。
     */
    static boolean autoResumeGateApplies(boolean internalResume, Integer autoResumeSegment) {
        return !internalResume && autoResumeSegment != null && autoResumeSegment > 0;
    }

    /**
     * 生成中插话（不打断）：把用户补充指示挂到活跃流的会话队列上，chatRequestTransformer
     * 在**每一轮**出站请求里携带（追加在消息尾部，流收尾清理）——不走 ChatMemory，避开
     * langchain4j replaceLast（出站请求最后一条 UserMessage 被换回原始消息）吞掉插话的问题。
     * 模型从下一轮起看到插话；插话经 transformer 注入出站请求的同时写入会话记忆（方案 A），
     * 后续每轮可见、压缩按正常消息折叠。最终作答轮到达的插话由收尾闸强制续跑一段消化
     * （方案 C）；续跑段再遇未消化插话才走 {@code interjection_undelivered} 事件下发，
     * 前端把气泡标记未送达并转正式消息自动补发。
     * 流结束（含超时摘除）时队列清空；预算耗尽场景 detach 条件保留，随「继续」续跑注入。
     *
     * @return ok=false 且 error=NO_ACTIVE_STREAM 表示当前没有进行中的流（前端回退普通发送）
     */
     public java.util.Map<String, Object> interject(String sessionId, String message, String clientId) {
         String sid = ensureSession(sessionId);
         String text = message == null ? "" : message.strip();
         if (text.isEmpty()) {
             return java.util.Map.of("ok", false, "error", "EMPTY");
         }
         if (text.length() > 2000) {
             text = text.substring(0, 2000);
         }
         // 准入与 owner 门禁改读统一运行态登记表（R6.2）：媒体回合无 hub，此前返回
         // NO_ACTIVE_STREAM——观看端插话被静默放行到普通发送（撞锁排队），owner 语义
         // 与 chat 流不一致。登记表覆盖两类回合，插话影响的是 agent 出站上下文，
         // 媒体回合同样生效（收尾统一下发 undelivered 转补发）。
         RuntimeEntry running = runtimeStreams.get(sid);
         if (running == null || running.userStopped()) {
             // 无活跃回合 / 已叫停余热流（幽灵流不该再被牵引）——前端回退普通发送，
             // 撞锁走 SESSION_BUSY 自动排队，撞余热锁走 blockedByStopped 自动排队
             return java.util.Map.of("ok", false, "error", "NO_ACTIVE_STREAM");
         }
         if (running.isClosing()) {
             // 收尾期条目（done 已发出、detach 与出表放锁之间的窗口）：插话送不到模型
             // （无下一轮）、undelivered 已摘发完毕，受理只会让气泡黑洞挂起——单独返回
             // CLOSING（PLAN-STOP-INTERJECT-QUEUE-UX B2），前端据此直接入箱带原气泡 id，
             // 不再落回普通发送撞锁（那条路径会删占位气泡再补一条，闪屏根因）
             return java.util.Map.of("ok", false, "error", "CLOSING");
         }
         // owner 收口（PLAN-MULTI-CLIENT-SESSION R1）：只有发起端（或未声明身份的无头端）可插话；
         // 观看端插话被拒 NOT_OWNER，前端提示等待。双方都有头且不一致才拒——兼容旧无头端。
         String ownerError = interjectOwnerError(running.ownerId, clientId);
         if (ownerError != null) {
             return java.util.Map.of("ok", false, "error", ownerError);
         }
         if (registry.pendingInterjectionCount(sid) >= MAX_INTERJECTIONS_PER_STREAM) {
             // 插话队列上限：防多端无上限积压拖垮出站请求长度（plan §1 症状 1）
             return java.util.Map.of("ok", false, "error", "TOO_MANY");
         }
         // 票据制（2026-12-19）：插话受理即生成票据 id，随 interjected / interjection_undelivered
         // 两个事件下发，前端气泡按 id 对账——同文本多条插话不再按文本误配
         String ticketId = AssistantRegistry.newTicketId();
         if (!registry.injectInterjection(sid, ticketId, interjectionText(text))) {
             // 插话闸门已关：流收尾序进入摘队列阶段（准入与摘队列之间竞态窗口的迟到插话）。
             // 送不到模型、也无 undelivered 事件可发——与无活跃流同语义，前端回退补发链路
             return java.util.Map.of("ok", false, "error", "NO_ACTIVE_STREAM");
         }
         int round = roundTracker.current(sid);
         StreamHub hub = streamHubs.get(sid);
         if (hub != null) {
             try {
                 // 插话上屏广播：经 hub 发到所有订阅端（含观看窗口），插话气泡不再只写在插话端本地
                 hub.send(SseEvent.interjected(ticketId, round, text));
             } catch (Exception ignored) {}
             return java.util.Map.of("ok", true, "round", round, "id", ticketId);
         }
         // 媒体回合（R6.2）：无 hub、无轮次消费（媒体 LLM 调用走分类器，不带插话
         // transformer）——受理即挂队列，收尾统一经 undelivered 转正式消息补发
         //（插话语义对齐 chat 流：不打断生成、不打进生成 prompt、收尾自动转正）。
         // 渠道观察者同步上「已插话」标记行（旧卡面板可见，与 chat 流口径一致）
         notifyObserverInterjection(sid, text);
         return java.util.Map.of("ok", true, "round", 0, "id", ticketId);
     }

     /** 插话注入模型的统一前缀（injectInterjection 携带）。 */
     private static String interjectionText(String text) {
         return "【用户插话】用户在本次回复生成期间补充了以下指示，请结合当前任务消化执行：\n" + text;
     }

    /** @return true=锁已移交流回调（流式路径），false=本次调用已同步完成，锁仍由当前线程持有 */
    private boolean doChatStream(ChatRequest request, SseEmitter emitter, String sessionId, String clientId) {
        // 断点续跑（中断横幅「从断点继续」）：先于意图分类分流——续跑消息是「继续当前任务：…」
        // 这类衍生短文本，过分类器会被关键词表截胡（e734395 教训），必须按中断回合存档的
        // family 直派原链路（research 任务不降级成 chat 人设/预算）
        if (request.getResumeTurnId() != null && !request.getResumeTurnId().isBlank()) {
            return resumeInterruptedTurn(request, emitter, sessionId, clientId);
        }
        // hook 门禁（PLAN-HOOKS）：UserPromptSubmit（deny/ask 拦截本轮）与 SessionStart
        // （首回合一次性注入）都先于意图分类——用户策略先于一切路由。上下文追加到消息尾，
        // 与 messageWithTags 拼接同向（模型看到的仍是「用户消息+附加段」）。
        top.dddpeter.himate.hooks.HookService.PromptGate gate =
                hooks.checkUserPrompt(sessionId, request.getMessage());
        if (gate.blocked()) {
            String notice = gate.notice();
            try {
                emitter.send(SseEvent.text(notice));
                emitter.send(SseEvent.done(sessionId));
                emitter.complete();
            } catch (Exception ignored) {}
            notifyObserverFinal(sessionId, notice, null, null);
            return false;
        }
        if (gate.additionalContext() != null && request.getMessage() != null) {
            request.setMessage(request.getMessage() + "\n\n" + gate.additionalContext());
        }
        String hookSessionCtx = hooks.sessionStartContext(sessionId);
        if (hookSessionCtx != null && !hookSessionCtx.isBlank() && request.getMessage() != null) {
            request.setMessage(request.getMessage() + "\n\n" + hookSessionCtx);
        }
        Intent intent = classifyIntent(request);
        ProfileRef ref = resolveProfile(request);

        try {
            if (intent == Intent.MEDIA_GENERATION) {
                // 只读档（ask/plan）：生图算「动手」，降级为提示文案（与 sync chat 同口径）
                if (chatModeService.readOnly(sessionId)) {
                    String deniedText = mediaDeniedInReadOnly(sessionId).getContent();
                    try {
                        emitter.send(SseEvent.text(deniedText));
                        emitter.send(SseEvent.done(sessionId));
                        emitter.complete();
                    } catch (Exception ignored) {}
                    notifyObserverFinal(sessionId, deniedText, null, null);
                    return false;
                }
                // 媒体生成不走 LLM 流式，直接执行，最后推 text+media 事件收口；
                // 占位文案（「正在生成，请稍候…」）已于 2026-12-15 移除——前端 text 事件是
                // 追加语义，占位会永久残留在媒体卡上方（收口文案「已为你生成图片」变双句）；
                // 过程步骤（润色提示词/生成媒体）以 tool_call/tool_result 透出，前端思考过程 UI 可见。
                // 过程步骤（润色提示词/生成媒体）以 tool_call/tool_result 透出，前端思考过程 UI 可见。
                // 登记 turn 类型：叫停放锁只认 media（sync 聊天写记忆不能早放锁）
                noHubTurnKinds.put(sessionId, "media");
                // 统一运行态登记（R6.1）：媒体回合与 chat 流同表，观看端 busy/全员刹车单一事实源
                final RuntimeEntry rtMedia = beginRuntimeStream(sessionId, clientId, "media", request.getMessage());
                // 插话闸门随媒体回合生命周期（R6.2）：interject 准入读登记表（媒体期同样
                // 受理），生成链路无轮次消费——收尾 drain 统一走 undelivered 补发
                resetInterjectionStateForTurn(sessionId, request.getMessage());
                try {
                    if (stoppedTurns.remove(sessionId) != null) {
                        // 叫停发生在生成开跑前：直接静默收尾（锁已被 cancelStream 提前释放），不再烧生图配额
                        rtMedia.markClosing(); // 终态前置标记：done 落地后插话即拒，前端落回排队
                        drainMediaInterjections(emitter, sessionId);
                        emitter.send(SseEvent.done(sessionId));
                        emitter.complete();
                        notifyObserverFinal(sessionId, "", "USER_STOPPED", null);
                        return false;
                    }
                    ChatResponse r = handleMedia(request, sessionId, sseMediaTrace(sessionId, emitter));
                    if (stoppedTurns.remove(sessionId) != null) {
                        // 用户已叫停本媒体回合（cancelStream 已提前放锁）：结果弃用静默收尾。
                        // 叫停不写记忆——用户已明确不要这次结果，写进去会让下一轮模型引用一张
                        // 被弃用的图；「停止后继续」也无需它（要重来会重新描述）
                        rtMedia.markClosing(); // 终态前置标记
                        drainMediaInterjections(emitter, sessionId);
                        emitter.send(SseEvent.done(sessionId));
                        emitter.complete();
                        notifyObserverFinal(sessionId, "", "USER_STOPPED", null);
                        return false;
                    }
                    String mediaText = r.getContent();
                    drainMediaInterjections(emitter, sessionId);
                    emitter.send(SseEvent.text(r.getContent()));
                    if (r.getFileUrl() != null) {
                        emitter.send(SseEvent.media(r.getMediaType(), r.getFileUrl()));
                        // 渠道卡片收尾文本拼媒体链接（本机地址外网不可达，仅作占位提示；PLAN §3.2 已知限制）
                        mediaText = mediaText + "\n\n[" + (r.getMediaType() == null ? "媒体" : r.getMediaType())
                                + "](" + r.getFileUrl() + ")";
                    }
                    // 媒体回合补写会话记忆：媒体链路不过 LLM，不补写则模型下一轮看不到本轮生成
                    // （2026-12-25 实测「我没生成任何图片」的根因）。失败降级不阻断播报
                    registry.appendTurnToMemory(sessionId, request.getMessage(), mediaText);
                    rtMedia.markClosing(); // 终态前置标记：done 落地后插话即拒，前端落回排队
                    emitter.send(SseEvent.done(sessionId));
                    emitter.complete();
                    notifyObserverFinal(sessionId, mediaText, null, null);
                    return false;
                } finally {
                    noHubTurnKinds.remove(sessionId);
                    endRuntimeStream(sessionId, rtMedia);
                    registry.removeInterjectionGate(sessionId);
                }
            }

            if (isImageRequest(request)) {
                // 图片理解走多模态流式：文字（含文档附件拼接）+ 全部图片一次性送入
                try {
                    dev.langchain4j.data.message.UserMessage um = buildMultimodalMessage(request, ref.profile());
                    String text = request.getMessage() == null || request.getMessage().isBlank()
                            ? "请描述这张图片的内容。" : request.getMessage();
                    var assistant = registry.streamAssistant(ref.id(), ref.profile(), AssistantRegistry.Family.CHAT);
                    StreamHub hub = createHub(emitter, sessionId, request, clientId);
                    streamToken(assistant.chatWithImage(um.contents(), sessionId), hub, sessionId, ref, text, "chat",
                            request.getAutoResumeSegment());
                    return true;
                } catch (IllegalArgumentException e) {
                    emitter.send(SseEvent.error(e.getMessage(), "IMAGE_INVALID"));
                    emitter.send(SseEvent.done(sessionId));
                    emitter.complete();
                    notifyObserverFinal(sessionId, null, "IMAGE_INVALID", e.getMessage());
                    return false;
                }
            }
            if (!modelFactory.streamingCapable(ref.profile())) {
                // 默认档案且仅 demo 端点可用：流式不支持中文 → 同步调用 + 分句推送
                streamSyncFallback(request, sessionId, intent, emitter);
                return false;
            } else if (intent == Intent.RESEARCH) {
                // 带工具的流式：LLM 可自主调用 MCP + SearXNG + 记忆/技能工具
                var assistant = registry.streamAssistant(ref.id(), ref.profile(), AssistantRegistry.Family.RESEARCH);
                StreamHub hub = createHub(emitter, sessionId, request, clientId);
                streamToken(assistant.chat(messageWithTags(request), sessionId), hub, sessionId, ref,
                        request.getMessage(), "research", request.getAutoResumeSegment());
                return true;
            } else if (intent == Intent.FILE_QA) {
                // 文档问答流式：解析文档文本注入模板，逐 token 推送；
                // 解析在 agent 循环之外，过程以 tool_call/tool_result 透出（思考过程 UI 可见，观看端不广播）
                // 2026-12-11：多文档全部解析拼接（原先只认 request.getFilePath() 单个，
                // 「一次发多份文档」在流式链路只会解析第一份）
                String parseToolId = UUID.randomUUID().toString();
                long parseStart = System.currentTimeMillis();
                java.util.List<ChatRequest.Attachment> docs = docAttachments(request);
                try {
                    emitter.send(SseEvent.toolCall(parseToolId, "parseDocument",
                            toolInput(docToolInput(docs))));
                } catch (Exception ignored) {
                }
                String docText;
                try {
                    docText = concatParsedDocuments(docs);
                } catch (Exception e) {
                    log.warn("文档解析失败: {}", e.getMessage());
                    try {
                        emitter.send(SseEvent.toolResult(parseToolId, "parseDocument",
                                "【失败】" + e.getMessage(), System.currentTimeMillis() - parseStart));
                    } catch (Exception ignored) {
                    }
                    emitter.send(SseEvent.error("文件解析失败: " + e.getMessage(), "FILE_PARSE"));
                    emitter.send(SseEvent.done(sessionId));
                    emitter.complete();
                    notifyObserverFinal(sessionId, null, "FILE_PARSE", "文件解析失败: " + e.getMessage());
                    return false;
                }
                try {
                    emitter.send(SseEvent.toolResult(parseToolId, "parseDocument",
                            "解析完成 " + docText.length() + " 字", System.currentTimeMillis() - parseStart));
                } catch (Exception ignored) {
                }
                var assistant = registry.streamAssistant(ref.id(), ref.profile(), AssistantRegistry.Family.CHAT);
                StreamHub hub = createHub(emitter, sessionId, request, clientId);
                // 只传文件不打字时给默认问题，避免空 user 消息被严格网关拒绝
                String question = request.getMessage() == null || request.getMessage().isBlank()
                        ? "请总结这篇文档的核心内容。" : request.getMessage();
                streamToken(assistant.chatAboutDocument(docText, question, sessionId), hub, sessionId, ref,
                        question, "chat", request.getAutoResumeSegment());
                return true;
            } else {
                // 简单聊天
                var assistant = registry.streamAssistant(ref.id(), ref.profile(), AssistantRegistry.Family.CHAT);
                StreamHub hub = createHub(emitter, sessionId, request, clientId);
                streamToken(assistant.chat(messageWithTags(request), sessionId), hub, sessionId, ref,
                        request.getMessage(), "chat", request.getAutoResumeSegment());
                return true;
            }
        } catch (Exception e) {
            if (isClientDisconnect(e)) {
                log.debug("SSE 客户端断开: sessionId={}", sessionId);
            } else {
                log.error("流式处理失败", e);
            }
            // 错误已经作为 SSE error 事件推给前端，必须用 complete() 收尾：completeWithError 会把
            // 异常抛回 DispatcherServlet，Spring 再往 text/event-stream 响应写 JSON 错误体
            // （HttpMessageNotWritableException + 整段「未处理异常」堆栈），纯属日志噪音。
            finishStreamWithError(emitter, e);
            notifyObserverFinal(sessionId, null, "UPSTREAM_FAIL",
                    e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            return false;
        }
    }

    /**
     * SSE 流异常收尾：把错误作为最后一个 error 事件推给前端，再正常 {@code complete()}。
     *
     * <p>不能用 {@code completeWithError(e)}：异常会被重新抛回 DispatcherServlet，
     * Spring 尝试往 {@code text/event-stream} 响应写 JSON 错误体，触发
     * {@code HttpMessageNotWritableException} 与整段「未处理异常」堆栈——前端早已从
     * error 事件拿到失败原因，这些日志纯属噪音。只有在错误事件都送不出去（连接已坏）时
     * 才退回 {@code completeWithError}，让容器按失败收尾。
     */
    static void finishStreamWithError(SseEmitter emitter, Exception e) {
        boolean errorSent = false;
        try {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            emitter.send(SseEvent.error(msg, "UPSTREAM_FAIL"));
            errorSent = true;
        } catch (Exception ignored) {
            // 连接已断，退化为容器级失败收尾
        }
        if (errorSent) {
            emitter.complete();
        } else {
            emitter.completeWithError(e);
        }
    }

    /** 断点续跑查询窗口：与中断横幅同口径，更久之前的中断不再续跑。 */
    private static final long RESUME_WINDOW_MS = 24 * 3600_000L;
    /** 续跑消息里携带的目标长度上限（task_goal 列本身钳 2000，超长截断加省略号）。 */
    private static final int RESUME_GOAL_MAX = 2000;

    /**
     * 从断点继续被中断的回合（PLAN-TURN-RESUME）：校验 {@code resumeTurnId} 是本会话
     * 时间窗内的 INTERRUPTED 回合 → 取其任务链目标（空回退原始消息）拼「继续当前任务：…」
     * → 按存档 family 直派主链路。消息形态与预算耗尽的自动续跑一致，天然命中
     * {@code isResumeLike}——新回合经 startTurn 继承原始目标（目标锚定每轮注入）、
     * streamToken 保留未消化插话队列；孤儿 tool_call 由 MessageSanitizer 合成中断结果兜底。
     *
     * @return true=锁已移交流回调；false=校验失败已同步收尾
     */
    private boolean resumeInterruptedTurn(ChatRequest request, SseEmitter emitter, String sessionId, String clientId) {
        try {
            var turnOpt = turnStore.findResumable(sessionId, request.getResumeTurnId().strip(), RESUME_WINDOW_MS);
            if (turnOpt.isEmpty()) {
                emitter.send(SseEvent.error("找不到可续跑的中断回合（可能已过期或已被处理），请改用「重新发送」。",
                        "RESUME_TURN_INVALID"));
                emitter.send(SseEvent.done(sessionId));
                emitter.complete();
                notifyObserverFinal(sessionId, null, "RESUME_TURN_INVALID", "找不到可续跑的中断回合。");
                return false;
            }
            var turn = turnOpt.get();
            ProfileRef ref = resolveProfile(request);
            if (!modelFactory.streamingCapable(ref.profile())) {
                emitter.send(SseEvent.error("当前模型档案不支持流式，断点续跑不可用，请改用「重新发送」。",
                        "RESUME_NOT_STREAMING"));
                emitter.send(SseEvent.done(sessionId));
                emitter.complete();
                notifyObserverFinal(sessionId, null, "RESUME_NOT_STREAMING", "当前模型档案不支持流式。");
                return false;
            }
            String goal = turn.taskGoal() == null || turn.taskGoal().isBlank()
                    ? turn.userMessage() : turn.taskGoal();
            String message = goal == null || goal.isBlank()
                    ? "继续"
                    : "继续当前任务：" + (goal.length() > RESUME_GOAL_MAX ? goal.substring(0, RESUME_GOAL_MAX) + "…" : goal);
            request.setMessage(message);
            boolean research = "research".equals(turn.family());
            var assistant = registry.streamAssistant(ref.id(), ref.profile(),
                    research ? AssistantRegistry.Family.RESEARCH : AssistantRegistry.Family.CHAT);
            StreamHub hub = createHub(emitter, sessionId, request, clientId);
            streamToken(assistant.chat(message, sessionId), hub, sessionId, ref, message,
                    research ? "research" : "chat", null);
            return true;
        } catch (Exception e) {
            log.error("断点续跑失败", e);
            finishStreamWithError(emitter, e);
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
            ProfileRef ref = resolveProfile(request);
            // SIMPLE_CHAT / RESEARCH 均用缓存的同步 assistant
            if (intent == Intent.RESEARCH) {
                fullText = registry.syncAssistant(ref.id(), ref.profile(), AssistantRegistry.Family.RESEARCH)
                        .research(request.getMessage(), sessionId);
            } else {
                fullText = registry.syncAssistant(ref.id(), ref.profile(), AssistantRegistry.Family.CHAT)
                        .chat(request.getMessage(), sessionId);
            }
        }

        for (String chunk : splitForStreaming(fullText)) {
            emitter.send(SseEvent.text(chunk));
            notifyObserver(sessionId, o -> o.onToken(chunk));
            Thread.sleep(40); // 轻微延迟，营造打字感
        }
        emitter.send(SseEvent.done(sessionId));
        emitter.complete();
        notifyObserverFinal(sessionId, fullText, null, null);
    }

    /** 按句末标点/换行切成流式片段，保留分隔符。支持中英文标点。 */
    private static java.util.List<String> splitForStreaming(String text) {
        if (text == null || text.isEmpty()) {
            return java.util.List.of();
        }
        java.util.List<String> chunks = new java.util.ArrayList<>();
        // 覆盖中文（。！？）+ 英文（.!?:;）+ 换行
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "[^。！？!?.?:;\\n]+[。！？!?.?:;\\n]?").matcher(text);
        while (m.find()) {
            String g = m.group();
            if (!g.isBlank()) {
                chunks.add(g);
            }
        }
        return chunks;
    }

    /**
     * 工具输出含场景信封（{@code {"copy":..,"scene":{"type":..,"data":..}}}）时发 scene SSE 事件。
     * 通用协议：不判断工具名，任何工具返回信封即发卡（PLAN-MEITUAN-COUPON M2）。
     */
    private static void emitSceneEvent(StreamHub hub, String toolOutput) {
        if (toolOutput == null || !toolOutput.contains("\"scene\"")) {
            return;
        }
        JSONObject o = JSONObject.parseObject(toolOutput);
        JSONObject scene = o == null ? null : o.getJSONObject("scene");
        if (scene == null) {
            return;
        }
        hub.send(SseEvent.scene(scene.getString("type"), scene.get("data")));
    }

    /**
     * 工具执行后广播预算进度事件（含轮数预算）：从 onToolExecuted 回调抽出（方法长度红线）。
     * 任一预算生效才发（全 -1 时跳过，与原逻辑一致）。
     */
    private void emitToolProgress(StreamHub hub, String sessionId, String family) {
        int[] progress = registry.progressSnapshot(sessionId);
        int roundsUsed = roundTracker.current(sessionId);
        int roundsMax = tuningSettings.roundTripsFor(family);
        if (progress[0] >= 0 || progress[2] >= 0 || roundsMax > 0) {
            try {
                hub.sendProcess("progress", SseEvent.progress(progress[0], progress[1],
                        progress[2], progress[3], roundsUsed, roundsMax));
            } catch (Exception ignored) {}
        }
    }

    /**
     * todo_write 后读回会话清单并发 todo 事件（PLAN-TASK-RAIL 批次结构）。
     * 走 {@code sendProcess}（快照键固定 "todo" 覆盖式，观看端 join 重放只带最新一条，
     * 与 round/progress 同构）；读库/发送失败旁路容错（currentBatches 已容错返回空列表）。
     */
    private void emitTodoEvent(StreamHub hub, String sessionId) {
        try {
            hub.sendProcess("todo", SseEvent.todo(todoBatchesOf(sessionId)));
        } catch (Exception ignored) {}
    }

    /** 「执行计划」按钮发出的消息前缀（PlanExecPanel → InputArea 派发）。 */
    static final String PLAN_EXEC_MESSAGE_PREFIX = "请按照上一份计划开始执行";

    /**
     * 回合开工的工作阶段处理（PLAN-AUTO-PLAN-EXECUTE T1/T2）：新任务消息重置并跑规则判定，续跑段继承；
     * 手动「执行计划」发来的消息按最近一份存档计划落清单并进入执行阶段（清单落库后补发 todo 事件）。
     * 阶段服务未装配（单测）时整体跳过。
     */
    private void beginWorkStage(String sessionId, String userMessage, Integer autoResumeSegment,
                                StreamHub hub) {
        if (workStages == null) {
            return;
        }
        workStages.beginTurn(sessionId, userMessage,
                top.dddpeter.himate.db.AgentTurnStore.isResumeLike(userMessage, autoResumeSegment));
        String message = userMessage == null ? "" : userMessage.strip();
        String path = message.startsWith(PLAN_EXEC_MESSAGE_PREFIX) ? planArchive.lastArchivePath(sessionId) : null;
        if (path == null) {
            return;
        }
        int seeded = top.dddpeter.himate.chat.PlanSubmitTools.seedChecklist(todoStore, sessionId, readPlanFile(path));
        workStages.enterExecute(sessionId, path);
        if (seeded > 0) {
            emitTodoEvent(hub, sessionId);
        }
    }

    /** 读回存档计划正文（读失败返回 null，调用方按「无清单」处理）。 */
    private static String readPlanFile(String path) {
        try {
            return java.nio.file.Files.readString(java.nio.file.Path.of(path),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 规划阶段回合收口（PLAN-AUTO-PLAN-EXECUTE T1）：模型没调 submitPlan 就收尾——在向用户提问则
     * 保持规划阶段等回答，否则视为放弃规划回到自由执行。
     */
    private void settlePlanStageQuietly(String sessionId, String assistantText) {
        if (workStages == null) {
            return;
        }
        try {
            workStages.settlePlanTurn(sessionId, assistantText);
        } catch (Exception e) {
            log.warn("规划阶段收口处理失败（忽略）: sessionId={} {}", sessionId, e.getMessage());
        }
    }

    /**
     * 会话任务清单 → todo 事件/读回接口载荷（PLAN-TASK-RAIL 批次结构；Controller 读回接口与 SSE 共用）。
     * 经 {@code TodoTools.currentBatches}（内部容错：读库失败返回空列表）转
     * {@code [{batchId,closedAt?,items:[{id,content,status,priority?,startedAt?,endedAt?,removedAt?}]}]}。
     */
    public List<Map<String, Object>> todoBatchesOf(String sessionId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (top.dddpeter.himate.db.TodoStore.TodoBatch batch : todoTools.currentBatches(sessionId)) {
            Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("batchId", batch.batchId());
            if (batch.closedAt() != null) {
                row.put("closedAt", batch.closedAt());
            }
            List<Map<String, Object>> items = new ArrayList<>();
            for (top.dddpeter.himate.db.TodoStore.TodoItem it : batch.items()) {
                Map<String, Object> item = new java.util.LinkedHashMap<>();
                item.put("id", it.id());
                item.put("content", it.content());
                item.put("status", it.status());
                if (it.priority() != null) {
                    item.put("priority", it.priority());
                }
                if (it.startedAt() != null) {
                    item.put("startedAt", it.startedAt());
                }
                if (it.endedAt() != null) {
                    item.put("endedAt", it.endedAt());
                }
                if (it.removedAt() != null) {
                    item.put("removedAt", it.removedAt());
                }
                items.add(item);
            }
            row.put("items", items);
            out.add(row);
        }
        return out;
    }

    /** 请求附件 → 观看端附件清单（name/path/kind）：kind 与前端 files 渲染口径一致（image/doc）。
     *  无附件/无有效路径返回空列表；name 缺省回退 path（2026-12-12 观看端附件同步）。 */
    private static List<Map<String, String>> userFilesOf(ChatRequest request) {
        List<ChatRequest.Attachment> atts = request.getAttachments();
        if (atts == null || atts.isEmpty()) {
            return List.of();
        }
        List<Map<String, String>> out = new ArrayList<>(atts.size());
        for (ChatRequest.Attachment a : atts) {
            if (a == null || a.getPath() == null || a.getPath().isBlank()) {
                continue;
            }
            out.add(Map.of(
                    "name", a.getName() == null || a.getName().isBlank() ? a.getPath() : a.getName(),
                    "path", a.getPath(),
                    "kind", "image".equalsIgnoreCase(a.getType()) ? "image" : "doc"));
        }
        return out;
    }

    /** 创建会话流广播器并登记（流结束后由 streamToken 回调移除）；同时接上压缩进度通知。 */
    private StreamHub createHub(SseEmitter emitter, String sessionId, ChatRequest request, String clientId) {
        StreamHub hub = new StreamHub(emitter, request.getMessage(),
                request.getClientUserMessageId(), request.getClientAssistantId(), clientId, userFilesOf(request));
        streamHubs.put(sessionId, hub);
        beginRuntimeStream(sessionId, clientId, "chat", request.getMessage());
        registry.setCompactionListener(sessionId,
                event -> {
                    hub.send(SseEvent.of("notice", compactionPayload(event)));
                    // 飞书卡片同步可见：折叠同步挡回合，compacting 期卡片必须有状态（2026-12-10）
                    notifyObserver(sessionId, o -> o.onCompaction(event.phase(),
                            event.messageCount(), event.estTokens()));
                });
        // 危险文件写入/危险命令的确认卡：工具登记确认后经此把 id 推给聊天窗口（多窗口经 hub 同步看到）
        // 新回合开始先清上一回合可能残留的「本轮全部放行」通行证（异常路径没走收尾时兜底）
        confirmService.clearRoundGrant(sessionId);
        registry.setFileConfirmNotifier(sessionId,
                (confirmId, description, kind) -> {
                    hub.send(SseEvent.confirmRequired(confirmId, description, kind));
                    notifyObserver(sessionId, o -> o.onConfirmRequired(confirmId, description, kind));
                });
        registry.setShellConfirmNotifier(sessionId,
                (confirmId, description, kind) -> {
                    log.info("确认通知已发出（shell）: session={} confirmId={} kind={}", sessionId, confirmId, kind);
                    hub.send(SseEvent.confirmRequired(confirmId, description, kind));
                    notifyObserver(sessionId, o -> o.onConfirmRequired(confirmId, description, kind));
                });
        // 计划审批的确认卡（PLAN-AUTO-PLAN-EXECUTE；仅开启「计划需确认」时才会触发）
        registry.setPlanConfirmNotifier(sessionId,
                (confirmId, description, kind) -> {
                    hub.send(SseEvent.confirmRequired(confirmId, description, kind));
                    notifyObserver(sessionId, o -> o.onConfirmRequired(confirmId, description, kind));
                });
        // 上游瞬态重试提示（PLAN-AUTO-PLAN-EXECUTE T6）：限流/断连后那几秒界面看着不动，
        // 推一条 notice(llm_retry) 让顶栏与消息流顶部说明「N 秒后自动重试」（不落消息体）
        if (llmTransientRetry != null) {
            llmTransientRetry.setListener(sessionId, (attempt, attemptsMax, backoffMs, code) -> {
                log.info("LLM 瞬态重试: session={} attempt={}/{} backoffMs={} code={}",
                        sessionId, attempt, attemptsMax, backoffMs, code);
                try {
                    hub.send(SseEvent.of("notice", java.util.Map.of("type", "llm_retry",
                            "attempt", attempt, "attemptsMax", attemptsMax, "backoffMs", backoffMs,
                            "code", code)));
                } catch (Exception ignored) {}
            });
        }
        // hook 执行轨迹事件（PLAN-HOOKS）：hook 完成即广播，前端思考过程区渲染决策
        hooks.setHookNotifier(sessionId, hub::send);
        // 上个回合遗留的未回执确认项（如用户停止后确认卡仍挂着）：新流首帧即补发，
        // 覆盖「确认卡广播时该窗口不在场、后续也未再 join」的丢失窗口
        replayPendingConfirms(sessionId, hub);
        return hub;
    }

    /**
     * 补发该会话仍在等待回执的确认卡。
     *
     * <p>confirm_required 是 fire-and-forget SSE 事件：广播时不在场的窗口（断线/刷新/
     * 新开的观看窗）永远收不到，而工具仍在阻塞等回执直到超时自动拒绝（2026-12-08 事故：
     * 前端 51 秒后 joinStream 只重放正文文本，确认卡整场未展示）。接入/开流时刻统一补发，
     * 配合前端 3 秒服务端发现轮询双保险。
     */
    private void replayPendingConfirms(String sessionId, StreamHub hub) {
        try {
            for (Map<String, Object> item : confirmService.pendingFor(sessionId)) {
                String description = item.get("description") != null
                        ? String.valueOf(item.get("description"))
                        : String.valueOf(item.get("command"));
                hub.send(SseEvent.confirmRequired(
                        String.valueOf(item.get("id")), description, String.valueOf(item.get("kind"))));
                notifyObserver(sessionId, o -> o.onConfirmRequired(String.valueOf(item.get("id")),
                        description, String.valueOf(item.get("kind"))));
                log.info("补发确认卡: session={} confirmId={}", sessionId, item.get("id"));
            }
        } catch (Exception e) {
            log.warn("补发确认卡失败: session={} {}", sessionId, e.getMessage());
        }
    }

    /** 压缩进度 → SSE notice 载荷（type=compacting/compacted/compaction_failed/degraded，前端顶栏提示）。
     *  包内可见供单测；增量/窗口/增长门/原因随事件透传，前端把「为什么压缩」讲完整（口径见 CompactionEvent 注释）。 */
    static Map<String, Object> compactionPayload(
            top.dddpeter.himate.memory.AutoCompactingChatMemory.CompactionEvent event) {
        Map<String, Object> data = new java.util.LinkedHashMap<>();
        data.put("type", event.phase());
        data.put("messageCount", event.messageCount());
        data.put("estTokens", event.estTokens());
        data.put("keptCount", event.keptCount());
        data.put("estTokensAfter", event.estTokensAfter());
        data.put("checkpointSeq", event.checkpointSeq());
        data.put("incrementTokens", event.incrementTokens());
        // 窗口口径与 usage 事件同源（复评 M4）：压缩事件未带窗口（档案未配）时也下发兜底窗口，
        // 前端展示「窗口 xxx」不再时有时无
        long window = event.contextWindow() > 0
                ? event.contextWindow()
                : top.dddpeter.himate.memory.AutoCompactingChatMemory.FALLBACK_CONTEXT_WINDOW;
        data.put("contextWindow", window);
        data.put("gateTokens", event.gateTokens());
        data.put("reason", event.reason());
        return data;
    }

    /** 当前正在流式输出的会话列表（跨浏览器"聊天中"动效与自动接入的数据源）。
     *  用户已叫停的流不列出——2026-12-06 事故：余热幽灵流在自然结束前仍留在本列表，
     *  没有前端叫停记录的客户端（另开标签/多窗口）3s 轮询据此自动接入，聊天「复活」。 */
    public java.util.List<Map<String, Object>> activeStreams() {
        return activeStreams(false);
    }

    /**
     * 活跃流列表。includeStopped=true 时已叫停的余热流也列出（带 stopped 标记）——供前端
     * 「停止后发消息」的排队重发轮询判断后台是否仍在收尾；展示/自动接入走默认重载（不含）。
     * 数据源=统一运行态登记表（R6.1），读取顺路执行 TTL 惰性收割（挂死流最后防线，无常驻线程）。
     */
    public java.util.List<Map<String, Object>> activeStreams(boolean includeStopped) {
        for (var e : runtimeStreams.entrySet()) {
            reapExpiredRuntime(e.getKey(), e.getValue());
        }
        return runtimeStreamPayloads(runtimeStreams, includeStopped);
    }

    /**
     * 运行态载荷组装（包内可见供单测）：默认用户已叫停的余热流不出现在列表里（2026-12-06
     * 幽灵流口径，登记表继承）；includeStopped=true 时带 stopped 标记列出（排队重发/余热
     * 感知用）。覆盖 chat 流与媒体回合——媒体回合此前不进任何列表，观看端全程错显「已处理」。
     */
    static java.util.List<Map<String, Object>> runtimeStreamPayloads(java.util.Map<String, RuntimeEntry> streams,
                                                                     boolean includeStopped) {
        java.util.List<Map<String, Object>> result = new ArrayList<>();
        for (var e : streams.entrySet()) {
            RuntimeEntry entry = e.getValue();
            boolean stopped = entry.userStopped();
            if (stopped && !includeStopped) {
                continue;
            }
            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("sessionId", e.getKey());
            item.put("startedAt", entry.startedAt);
            item.put("userMessage", entry.userMessage);
            item.put("ownerId", entry.ownerId);
            item.put("kind", entry.kind);
            if (stopped) {
                item.put("stopped", true);
            }
            if (entry.isClosing()) {
                // 收尾期标记（2026-12-15）：前端 ownerBusy 判定排除 closing 条目——done 已发出但登记表未出表的窗口内，输入框不再走插话语义
                item.put("closing", true);
            }
            result.add(item);
        }
        return result;
    }

    /** 观看窗口接入正在运行的会话流（多开窗口同步观看）。无进行中的流或 hub 已收尾时推 done 收尾。 */
    public void joinStream(String sessionId, SseEmitter emitter) {
        StreamHub hub = streamHubs.get(sessionId);
        if (hub != null && hub.join(emitter)) {
            // join 只重放正文文本：广播早于接入的确认卡在此补发（否则阻塞工具等不到回执）
            replayPendingConfirms(sessionId, hub);
            return;
        }
        try {
            emitter.send(SseEvent.done(sessionId));
            emitter.complete();
        } catch (Exception ignored) {}
    }

    /**
     * 前端「停止」：脱离本会话流的订阅，并<b>尽快交还会话锁</b>。
     *
     * <p>停止状态<b>以后端为权威事实源</b>（2026-12-06 事故：只记前端 localStorage 时，
     * 没有该记录的客户端 3s 自动接入把余热流重新接回聊天窗）：{@code markUserStopped} 后
     * 前端「聊天中」动效失去数据源、join 一律拒绝。
     *
     * <p>langchain4j 1.18 流式无取消句柄，底层生成无法硬中断——停止语义=所有客户端立即静默，
     * 余热幽灵流在后台静默跑完。锁的归还被两条路兜住（同日二次事故：幽灵流挂死导致会话锁
     * 永久占用、该会话后续消息全部静默卡死）：① 幽灵流自然收尾照常放锁（所有权校验防顶替）；
     * ② 登记 {@code STOP_GRACE_MS} 废弃看门狗——宽限窗内未收尾（挂死/超长生成）即强制放锁+
     * 写终态。宽限窗内新消息经 {@code stoppedTurns} 正确走 blockedByStopped 排队（新流拿锁时
     * 清除），前端排队轮询见条目消失即重发，锁释放后秒级续上。幽灵流若在放锁后仍写入
     * ChatMemory，由保留区「畸形消息序列修复」自愈兜底。幂等；无进行中的流时为空操作。
     */
    /**
     * 前端「停止」：<b>真停止</b>——① 停止信号置位，正在运行的 agent 循环在下一个工具边界
     * 抛 {@link UserStoppedException} 自杀；② 在途 LLM 流经 {@code LlmStreamCancellation}
     * <b>物理掐断</b>——SSE parsingHandle.cancel() 关流断连，正在生成的思考/正文当刻停止
     * （毫秒级），监听器终态翻译为 UserStoppedException 走 onError 专路收口（INTERRUPTED
     * + 立即放锁），而不是余热跑完。
     *
     * <p>未归属到会话的在途调用无法掐断（自愈重试在回调线程上直发、媒体/无会话链路）：
     * 退回既有兜底——尾流自然流完（秒级）、下一个工具边界自杀、废弃看门狗强制收口。
     * langchain4j 1.18 模型层无取消句柄（{@code ResponseHandle} 构造后即弃、
     * {@code StreamingHandle} 为 CancellationUnsupported 空实现），HTTP 层的 SSE
     * parsingHandle 是唯一物理通道，由 StopCapableHttpClient 装饰层接出。
     *
     * <p>防线留存（挂死腰卫）：① 自然收尾照常放锁（所有权校验防顶替）；② 废弃看门狗
     * （宽限窗内未收尾即强制放锁+写终态）——物理掐断后本路径大概率空转，但保留着
     * 「LLM 尾流卡死」的最后兑底。stoppedTurns 让窗口内撞锁重发走 blockedByStopped。
     * 幂等；无进行中的流时仍置停止信号（可能只杀到插话前的空窗），媒体回合照旧立即放锁。
     */
    /**
     * 取会话当前的活动流广播器（子代理过程事件转发用，PLAN-SUBAGENT-VISUAL）。
     *
     * <p>子代理在<b>自己的线程</b>里跑，要让前端看到它的 turns 与工具调用，就得把事件
     * 投到主会话正在运行的那条流上。工具的 memoryId 就是主会话 id，故路由天然正确。
     *
     * <p>无活动流（同步链路/流已收尾）返回 null——子代理此时不转发事件（照旧只落库审计），
     * 绝不因可视化拖慢或打断子代理。
     */
    StreamHub hubForSession(String sessionId) {
        if (sessionId == null) {
            return null;
        }
        return streamHubs.get(sessionId);
    }

    public void cancelStream(String sessionId) {
        if (sessionId == null) {
            return;
        }
        // 真停止核心：先置信号再动 hub——工具边界检查只看信号，不依赖 hub 状态
        stopSignals.stop(sessionId);
        // 真停止·物理掐断：在途 LLM 流（思考/正文生成中）关流断连，幽灵秒死而非余热跑完；
        // 已 completeAll 静默的客户端不再看到任何迟到 token，服务端生成同步停止
        llmCancellation.cancel(sessionId);
        StreamHub hub = streamHubs.get(sessionId);
        if (hub == null) {
            // 无 hub 的占锁者：媒体生成分支（不建 hub、不写会话记忆）→ 立即放锁 + 结果弃用标记，
            // 在途生图调用完成后弃用静默收尾——锁即刻释放，「停止后继续」马上开新流；
            // 遗留同步 /chat 回合（写会话记忆）不动，维持原语义（前端不使用同步链路）
            if ("media".equals(noHubTurnKinds.get(sessionId))) {
                stoppedTurns.put(sessionId, Boolean.TRUE);
                // 媒体回合叫停先关闸摘插话（R6.2，与 chat 流口径一致）：锁即刻释放后
                // 闸门若残留开着，余热窗口内迟到插话会被受理进无人消费的队列（静默吞）
                try {
                    registry.closeInterjectionGate(sessionId);
                    registry.drainUnconsumedInterjections(sessionId);
                    registry.removeInterjectionGate(sessionId);
                } catch (Exception e) {
                    log.warn("媒体回合叫停摘插话失败: sessionId={} error={}", sessionId, e.getMessage());
                }
                unlockSession(sessionId);
                runtimeStreams.remove(sessionId); // 媒体回合即刻出表（锁已同步释放）
                log.info("媒体回合叫停：立即放锁+结果弃用标记: sessionId={}", sessionId);
            }
            return;
        }
        // 叫停前先摘未消费插话并下发（订阅者还在场）：completeAll 之后通道关闭，收尾器的
        // 常规兜底（幽灵流自然结束时）将无人可发，用户补充指示会静默蒸发。摘队列同时让
        // 幽灵流后续轮次不再被插话牵引——停止就该连插话一起停。前端把未送达文本转正式
        // 消息补发 → 撞余热锁 → blockedByStopped 自动排队 → 收尾完成后发出。
        try {
            registry.closeInterjectionGate(sessionId); // 关闸先于摘队列：叫停后余热窗口内迟到插话拒绝，不再吞掉
            var undelivered = registry.drainUnconsumedInterjections(sessionId);
            if (!undelivered.isEmpty()) {
                hub.send(SseEvent.interjectionUndelivered(undelivered));
                log.info("叫停时下发未送达插话 {} 条: sessionId={}", undelivered.size(), sessionId);
            }
            registry.removeInterjectionGate(sessionId);
        } catch (Exception e) {
            log.warn("叫停时下发未送达插话失败: sessionId={} error={}", sessionId, e.getMessage());
        }
        log.info("会话流取消（真停止：在途 LLM 流已物理掐断 + 工具边界自杀；锁由自杀/收尾/"
                + STOP_GRACE_MS / 1000 + "s 看门狗兑底归还）: sessionId={}", sessionId);
        hub.markUserStopped();
        // 运行态同步打余热标记（includeStopped 视角的 stopped 字段）；条目随收尾器 release 出表
        RuntimeEntry rtStopped = runtimeStreams.get(sessionId);
        if (rtStopped != null) {
            rtStopped.stoppedAtStamp();
        }
        // 停止即出表（PLAN-STOP-INTERJECT-QUEUE-UX B1）：前端 3s 轮询立刻看不到该会话条目，
        // 从源头消除「点停止后余热条目被轮询接回、冒幽灵气泡」。锁与 stoppedTurns 标记保留——
        // 窗口内撞锁重发仍走 blockedByStopped 排队，收尾器 release 时按所有权校验放锁
        runtimeStreams.remove(sessionId);
        // 叫停先发带 stopped 标记的 done：completeAll 只关连接不发事件，另一端窗口的流会像
        // 「正常结束」一样收尾——空正文渲染成「(回复为空)」空气泡。补这个终态事件后，
        // 所有窗口统一落「用户已终止操作」语义
        hub.send(SseEvent.done(sessionId, true));
        hub.completeAll();
        // 渠道观察者立即收口（尾流 token 因 done 守卫不再上卡）；本地窗口的取消不涉及观察者
        notifyObserverFinal(sessionId, null, "USER_STOPPED", null);
        // stoppedTurns：窗口内撞锁重发走 blockedByStopped（前端静默重试而非手动重试错误卡）；新流拿锁时清除
        stoppedTurns.put(sessionId, Boolean.TRUE);
        StreamFinale finale = streamFinishers.get(sessionId);
        if (finale != null) {
            finale.detach();
            finale.abandonAfter(STOP_GRACE_MS);
        } else {
            // 收尾器未登记（回合卡在压缩/请求构建等前置阶段，还没走到 streamToken）：
            // 此前这里是空操作，「15s 看门狗兑底归还」承诺落空——锁被幽灵占着，前端
            // blockedByStopped 排队重发变成无限风暴（2026-12-08 事故：81s 刷了上百条请求）。
            // 到点仍未登记则强制放锁；幽灵中途登记了收尾器则移交标准宽限窗，避免双流并发。
            schedulePreStreamStopWatchdog(sessionId, hub);
        }
    }

    /**
     * 前置阶段叫停兑底：登记一次性看门狗，STOP_GRACE_MS 后收尾器仍未出现则强制放锁+清挂件。
     * 与 {@link StreamFinale#abandonAfter} 同一执行器；幽灵若在窗口内登记了收尾器，转交其
     * 宽限窗接管（本看门狗到点空转）。幂等：同一会话重复 cancel 不重复登记。
     *
     * <p>身份校验（评审 R1）：{@code hubAtStop} 是 cancelStream 时刻的 hub 快照。到点时若
     * 停止标记已被消费（新回合拿锁即清）或 hub 已被新流顶替 → 幽灵场景不再成立（会话已被
     * 接管），看门狗空转——绝不 detach 新回合的收尾器、绝不强制放锁，防误杀健康回合与
     * 双流并发写记忆。幽灵自己永远不会再换 hub（hub 每流只建一次），快照比对可靠。
     */
    private void schedulePreStreamStopWatchdog(String sessionId, StreamHub hubAtStop) {
        // 复审 Y1：槽位值=hub 快照。同代际重复 cancel 幂等不重登；跨代际（hub 已换）替换
        // 快照并补登新看门狗——防旧槽位被偷走后，新回合的前置叫停失去唯一强制放锁兜底。
        // 旧回调到点经身份比对自然空转，两参 remove 只摘自己的条目，互不踩踏。
        StreamHub prev = preStreamStopWatchdogs.put(sessionId, hubAtStop);
        if (prev == hubAtStop) {
            return;
        }
        try {
            ghostWatchdog.schedule(() -> {
                preStreamStopWatchdogs.remove(sessionId, hubAtStop);
                if (watchdogSessionTakenOver(stoppedTurns, streamHubs, sessionId, hubAtStop)) {
                    log.info("前置叫停看门狗到点：会话已被新回合接管，跳过强制放锁: sessionId={}", sessionId);
                    return;
                }
                StreamFinale later = streamFinishers.get(sessionId);
                if (later != null) {
                    later.detach();
                    later.abandonAfter(STOP_GRACE_MS);
                    return;
                }
                log.warn("叫停后宽限期结束仍未登记收尾器（前置阶段卡死？），强制放锁: sessionId={}", sessionId);
                unlockSession(sessionId);
                runtimeStreams.remove(sessionId);
                StreamHub hub = streamHubs.remove(sessionId);
                if (hub != null) {
                    hub.completeAll();
                }
                roundTracker.remove(sessionId);
                registry.unbindEffort(sessionId);
                registry.setCompactionListener(sessionId, null);
                registry.setCurrentTaskSupplier(sessionId, null);
                registry.setFileConfirmNotifier(sessionId, null);
                registry.setShellConfirmNotifier(sessionId, null);
                registry.setPlanConfirmNotifier(sessionId, null);
                hooks.setHookNotifier(sessionId, null);
                clearLlmRetryListener(sessionId);
                confirmService.clearRoundGrant(sessionId);
                registry.setStopCheck(sessionId, null);
                notifyObserverFinal(sessionId, null, "INTERRUPTED", null);
            }, STOP_GRACE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            preStreamStopWatchdogs.remove(sessionId, hubAtStop);
            log.warn("叫停兑底看门狗登记失败（跳过）: sessionId={} error={}", sessionId, e.getMessage());
        }
    }

    /**
     * 看门狗到点身份判定（评审 R1，抽包可见便于测试）：停止标记已被消费（新回合拿锁即清）
     * 或 hub 已被新流顶替 → 会话已被接管，看门狗应空转。
     */
    static boolean watchdogSessionTakenOver(ConcurrentHashMap<String, Boolean> stoppedTurns,
                                            ConcurrentHashMap<String, StreamHub> streamHubs,
                                            String sessionId, StreamHub hubAtStop) {
        return stoppedTurns.get(sessionId) == null || streamHubs.get(sessionId) != hubAtStop;
    }

    /**
     * SSE 超时兜底：登记看门狗防止上游挂死时会话锁永久占用。<b>不摘任何挂件</b>——幽灵流
     * 保活：观看窗口重连继续收实时事件、轮次追踪继续落库、确认通知与压缩监听照常工作。
     * 收尾器条目<b>留在原处</b>：幽灵流仍是锁与回合终态的所有者，其自然收尾经所有权校验
     * 放锁并写入真实终态（同步执行完整摘除）；条目被顶替（新流开工）时迟到回调才会被校验拦下。
     * 幂等；无登记时为空操作。
     */
    public void abortStream(String sessionId) {
        if (sessionId == null) {
            return;
        }
        StreamFinale finale = streamFinishers.get(sessionId);
        if (finale == null) {
            return;
        }
        log.warn("SSE 超时，幽灵流保活（挂件不摘，锁与终态留给幽灵流自然收尾，看门狗兜底）: sessionId={}", sessionId);
        try {
            finale.abort();
        } catch (Exception e) {
            log.warn("幽灵流登记失败: sessionId={} error={}", sessionId, e.getMessage());
            // 登记失败也要把锁放掉，否则会话永久卡死；条目一并清掉并完整摘除，幽灵流的迟到
            // 回调（self.run 的所有权校验）会因条目缺失而不再走 finish，不会双重放锁
            streamFinishers.remove(sessionId, finale);
            finale.detach();
            finale.release(top.dddpeter.himate.db.AgentTurnStore.FAILED, "超时登记失败");
        }
    }

    /**
     * 插话队列与闸门的回合初始化：开工清残留插话（TOCTOU 守卫——收尾后到达的插话会
     * 残留到队列里，串进下一个无关回合），例外：以「继续」开头的续跑消息保留队列
     * ——预算耗尽后用户/自动续跑的「继续」要能带上未消化的插话。同时打开插话闸门
     * （KNOWN-ISSUE-INTERJECT-TAIL-RACE）：准入（hub 在）与收尾摘队列之间的竞态窗口内，
     * 迟到插话会被静默吞掉。闸门在收尾摘队列时 CAS 关闭，injectInterjection 拒绝，
     * 前端回退补发链路（与 NO_ACTIVE_STREAM 同语义）。
     */
    private void resetInterjectionStateForTurn(String sessionId, String userMessage) {
        String msgHead = userMessage == null ? "" : userMessage.strip();
        if (!msgHead.startsWith("继续")) {
            registry.clearInterjections(sessionId);
        }
        registry.openInterjectionGate(sessionId);
    }

    /**
     * 媒体回合插话收尾（R6.2）：媒体链路无轮次消费（LLM 调用走分类器不带插话
     * transformer），生成期间受理的插话全部经 {@code interjection_undelivered}
     * 事件下发——前端标「未送达」并转正式消息自动补发，与 chat 流最终作答轮
     * 插话同语义（不静默吞、不进媒体 prompt）。关闸先于摘队列：收尾窗口内的
     * 迟到插话被 interject 拒绝（NO_ACTIVE_STREAM，前端走补发链路），不残留。
     */
    private void drainMediaInterjections(SseEmitter emitter, String sessionId) {
        try {
            registry.closeInterjectionGate(sessionId);
            var undelivered = registry.drainUnconsumedInterjections(sessionId);
            if (!undelivered.isEmpty()) {
                try {
                    emitter.send(SseEvent.interjectionUndelivered(undelivered));
                } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            log.warn("媒体回合插话收尾失败: sessionId={} error={}", sessionId, e.getMessage());
        }
    }

    /**
     * 插话续跑闸（方案 C，PLAN-INTERJECT-MEMORY-PERSIST，纯函数便于单测）：
     * 首段（autoResumeSegment == null）且存在未消化插话时才续跑——续跑段再遇未消化插话
     * 不接力，照旧走 undelivered，防无限续跑烧钱。
     */
    static boolean interjectionResumeGateApplies(Integer autoResumeSegment, boolean hasUnconsumed) {
        return autoResumeSegment == null && hasUnconsumed;
    }

    /**
     * 流式完成收口（onCompleteResponse 抽出，streamToken 控制行数）。
     * 输出截断收口（PLAN-OUTPUT-TRUNCATED-RESUME）：finishReason=LENGTH 且正文非空——
     * 回复被 maxTokens 硬截，文本已落记忆但回合到此为止。同 BUDGET_EXHAUSTED 口径：
     * 进度全在，保留插话队列 + autoResumeExtras 下发，前端自动补发「继续当前任务」续写
     * （l 层只判废 LENGTH+工具调用，LENGTH+纯文本此前无人接管）。首段截断才续，续跑段
     * 再截断不再自动续——防「maxTokens 恰好贴着任务体量」时无限接力烧钱。
     */
    private void finishComplete(StreamHub hub, ProfileRef ref, String sessionId,
            dev.langchain4j.model.chat.response.ChatResponse resp, long streamStart, String turnId,
            Integer autoResumeSegment, java.util.concurrent.atomic.AtomicBoolean keepInterjections,
            RuntimeEntry rtEntry, Runnable self) {
        long totalMs = (System.nanoTime() - streamStart) / 1_000_000L;
        emitUsage(hub, ref, sessionId, resp, totalMs, roundTracker.current(sessionId));
        archivePlanQuietly(hub, sessionId, resp.aiMessage() == null ? null : resp.aiMessage().text());
        recordTopicQuietly(sessionId, rtEntry, resp.aiMessage() == null ? null : resp.aiMessage().text());
        settlePlanStageQuietly(sessionId, resp.aiMessage() == null ? null : resp.aiMessage().text());
        var truncatedMsg = resp.aiMessage();
        boolean outputTruncated = truncatedMsg != null
                && truncatedMsg.text() != null && !truncatedMsg.text().isBlank()
                && resp.finishReason() == dev.langchain4j.model.output.FinishReason.LENGTH;
        if (outputTruncated && autoResumeSegment == null) {
            keepInterjections.set(true);
            String msg = "本条回复触及模型输出上限（maxTokens）被截断。已生成内容已保留，"
                    + "发送「继续」会接着写完剩余部分。";
            log.warn("输出被 token 截断（finishReason=LENGTH），走自动续跑: sessionId={} turnId={}",
                    sessionId, turnId);
            hub.send(SseEvent.error(msg, "OUTPUT_TRUNCATED", null, autoResumeExtras(turnId)));
            notifyObserverFinal(sessionId, null, "OUTPUT_TRUNCATED", msg);
            scheduleBackendAutoResume(sessionId, turnId, "chat", autoResumeSegment);
            self.run();
            return;
        }
        if (outputTruncated) {
            // 续跑段再次截断：不再自动接力，截断文本照常展示，提示用户手动处理
            String msg = "续写内容再次触及输出上限被截断。可发「继续」人工接力，"
                    + "或调大模型档案的 maxTokens。";
            log.warn("续跑段输出再次截断，不自动接力: sessionId={} turnId={}", sessionId, turnId);
            markClosingQuietly(rtEntry);
            try {
                hub.send(SseEvent.error(msg, "OUTPUT_TRUNCATED", null));
            } catch (Exception ignored) {}
            notifyObserverFinal(sessionId, null, "OUTPUT_TRUNCATED", msg);
            self.run();
            return;
        }
        // 方案 C（PLAN-INTERJECT-MEMORY-PERSIST）：插话未消化不许收尾——对齐 deepseek-harness
        // 「队列非空不许结束回合」。最终作答轮到达的插话此前走 undelivered→前端补发新回合，
        // 打断当前任务流；改为后端直接续跑一段把插话消化掉（复用 OUTPUT_TRUNCATED 的续跑链路：
        // 段数上限 + claimAutoResume 原子互斥 + 用户叫停作废）。只在首段触发——续跑段再遇
        // 未消化插话不接力，照旧走 undelivered，防无限续跑烧钱。
        if (interjectionResumeGateApplies(autoResumeSegment, registry.hasUnconsumedInterjections(sessionId))) {
            keepInterjections.set(true);
            String msg = "你刚才的插话还没被处理，正在自动继续。";
            log.info("插话未消化，强制续跑一段: sessionId={} turnId={}", sessionId, turnId);
            // 与 OUTPUT_TRUNCATED 同款：发 error 带 autoResumeExtras——前端在线时先手解除 busy
            // 并自动续跑；后端 scheduleBackendAutoResume 延迟兜底（前端不在线时接管）
            hub.send(SseEvent.error(msg, "INTERJECTION_PENDING", null, autoResumeExtras(turnId)));
            notifyObserverFinal(sessionId, null, "INTERJECTION_PENDING", msg);
            scheduleBackendAutoResume(sessionId, turnId, "chat", autoResumeSegment);
            self.run();
            return;
        }
        // 完成闸门（PLAN-AUTO-PLAN-EXECUTE T4）：执行阶段清单未完成不许收工——同插话闸的续跑链路；
        // 无进展或达续跑上限则只提示并记 resume_blocker，停手交人工。清单全部完成的收口也在其中
        if (completionGateContinues(hub, sessionId, turnId, autoResumeSegment, keepInterjections)) {
            self.run();
            return;
        }
        // 收尾期标记前置（PLAN-INTERJECT-TAIL-QUEUE）：先置 closing 再发 done——done 后插话即拒，前端落回排队
        markClosingQuietly(rtEntry);
        try {
            hub.send(SseEvent.done(sessionId));
        } catch (Exception ignored) {}
        notifyObserverFinal(sessionId, null, null, null);
        self.run();
    }

    /** 摘除本会话的瞬态重试监听（流收尾三处出口统一调用；无通道时空转）。 */
    private void clearLlmRetryListener(String sessionId) {
        if (llmTransientRetry != null) {
            llmTransientRetry.setListener(sessionId, null);
        }
    }

    /** 完成闸门的错误码：清单未完成。载荷带 autoResume 的是正常流转，不带的是停手提示。 */
    static final String CODE_TODOS_PENDING = "TODOS_PENDING";

    /**
     * 完成闸门（PLAN-AUTO-PLAN-EXECUTE T4）：执行阶段的回合自然收尾时任务清单仍有未完成项 →
     * 不收尾，续跑一段把清单做完；无进展或达续跑上限则只提示并记 resume_blocker，停手交人工。
     * 闸门自带开关，不随 auto-resume（它有机械完成判据与续跑上限）；用户叫停后不触发。
     *
     * @return true = 已接管收尾（调用方只跑 self）；false = 照常收尾
     */
    private boolean completionGateContinues(StreamHub hub, String sessionId, String turnId,
                                            Integer autoResumeSegment,
                                            java.util.concurrent.atomic.AtomicBoolean keepInterjections) {
        if (workStages == null || stoppedTurns.containsKey(sessionId) || hub.isUserStopped()) {
            return false;
        }
        top.dddpeter.himate.chat.WorkStageService.GateDecision decision;
        try {
            decision = workStages.evaluateGate(sessionId, todoTools.currentBatchItems(sessionId),
                    tuningSettings.planCompletionGateEnabled(), tuningSettings.planGateMaxContinuations());
        } catch (Exception e) {
            log.warn("完成闸门判定异常，按不适用处理: sessionId={} {}", sessionId, e.getMessage());
            return false;
        }
        if (decision.idle()) {
            return false;
        }
        String msg = "任务清单还有 " + decision.unfinished() + " 项未完成，"
                + (decision.proceed() ? "正在自动继续。" : "已停止自动继续：" + decision.blockReason());
        log.info("完成闸门: sessionId={} proceed={} unfinished={} {}",
                sessionId, decision.proceed(), decision.unfinished(), decision.blockReason());
        if (!decision.proceed()) {
            turnStore.markResumeBlocker(turnId, decision.blockReason());
            try {
                hub.send(SseEvent.error(msg, CODE_TODOS_PENDING, null));
            } catch (Exception ignored) {}
            notifyObserverFinal(sessionId, null, CODE_TODOS_PENDING, msg);
            return false;
        }
        keepInterjections.set(true);
        // 与 OUTPUT_TRUNCATED 同款：前端在线时先手解除 busy 并自动续跑；后端延迟兜底（前端不在线时接管）
        java.util.Map<String, Object> extras = autoResumeExtras(turnId);
        extras.put("autoResume", Boolean.TRUE);
        extras.put("resumeMessage", decision.message());
        try {
            hub.send(SseEvent.error(msg, CODE_TODOS_PENDING, null, extras));
        } catch (Exception ignored) {}
        notifyObserverFinal(sessionId, null, CODE_TODOS_PENDING, msg);
        scheduleBackendAutoResume(sessionId, turnId, "chat", autoResumeSegment, decision.message());
        return true;
    }

    private void streamToken(dev.langchain4j.service.TokenStream stream, StreamHub hub, String sessionId,
                             ProfileRef ref, String userMessage, String family, Integer autoResumeSegment) {
        resetInterjectionStateForTurn(sessionId, userMessage);
        // 回合模式快照锁定（PLAN-PLAN-MODE-AUTOSAVE 复评 L3）：收口判定读本回合开工时的模式，
        // 回合中途用户切档（plan→craft）不会让本回合计划误判不落盘
        chatModeService.lockTurnMode(sessionId);
        // 回合级工作阶段（PLAN-AUTO-PLAN-EXECUTE）：新任务消息重置并跑规则判定，续跑段继承
        beginWorkStage(sessionId, userMessage, autoResumeSegment, hub);
        // 压缩摘要注入进行中任务：供给器查活跃回合的任务链目标（续跑回合继承原始目标，旧数据回退 user_message）
        registry.setCurrentTaskSupplier(sessionId, () -> activeTaskGoalOf(sessionId));
        // 回合落盘（日志性质）：开启失败时 turnId=null，本回合所有写入判空跳过
        final String turnId = startTurnQuietly(sessionId, userMessage, autoResumeSegment, family);
        final RuntimeEntry rtEntry = runtimeStreams.get(sessionId); // 快照：release 时两参 remove 出表
        // 预算耗尽 detach 保留插话队列（onError 置位）随「继续」续跑注入；正常结束/超时照旧清理
        final java.util.concurrent.atomic.AtomicBoolean keepInterjections =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        // 收尾控制三段分离：abort（幽灵期轻量，不摘任何挂件）/ detach（真正结束的完整摘除）/ release（放锁+终态）。
        // 自然结束（onComplete/onError）走 self → finish()（完整摘除+放锁）；SSE 超时走 abortStream → abort()——幽灵流保活：
        // hub/轮次追踪/通知器/任务供给器留下，重连窗口继续收实时事件、预算表继续落库；锁与终态留给幽灵流自然收尾（防"放锁的幽灵流"并发写记忆），看门狗兜底强制终结。
        final StreamFinale finale = new StreamFinale(turnId, ghostWatchdog,
                () -> {
                    // 幽灵期刻意什么都不摘：死掉的旧订阅者由 hub 广播失败自清理，joinStream 重连仍能看到幽灵流实时进度
                },
                () -> {
                    // 未送达插话先摘先发（事件通道随后关闭）；收尾期标记：终态已发出，此后 interject 一律拒绝
                    markClosingQuietly(rtEntry);
                    if (!keepInterjections.get()) {
                        registry.closeInterjectionGate(sessionId); // 关闸先于摘队列：此后迟到插话拒绝，不再吞掉
                        var undelivered = registry.drainUnconsumedInterjections(sessionId);
                        if (!undelivered.isEmpty()) {
                            try {
                                hub.send(SseEvent.interjectionUndelivered(undelivered));
                            } catch (Exception ignored) {}
                        }
                    }
                    registry.removeInterjectionGate(sessionId); // 条目清理（keep 场景一并：续跑完成后开新流重置闸门）
                    // 先摘 hub 再 completeAll：倒序窗口内 chatStream 的 join 会拿到已收尾的死 hub
                    // （订阅者挂进去既收不到事件也收不到 complete，挂到超时）——摘掉后 join 走 closed 拒绝
                    streamHubs.remove(sessionId);
                    hub.completeAll();
                    roundTracker.remove(sessionId);
                    registry.unbindEffort(sessionId);
                    registry.setCompactionListener(sessionId, null);
                    registry.setCurrentTaskSupplier(sessionId, null);
                    registry.setFileConfirmNotifier(sessionId, null);
                    registry.setShellConfirmNotifier(sessionId, null);
                    registry.setPlanConfirmNotifier(sessionId, null);
                    hooks.setHookNotifier(sessionId, null);
                    clearLlmRetryListener(sessionId);
                    confirmService.clearRoundGrant(sessionId);
                    registry.setStopCheck(sessionId, null);
                    // 回合模式快照用完即弃（幂等）：下回合开工会重新锁
                    chatModeService.clearTurnMode(sessionId);
                },
                (status, error) -> {
                    endRuntimeStream(sessionId, rtEntry);
                    unlockSession(sessionId);
                    // 会话键表解绑线程无关（回调线程上执行）；入口线程的 ThreadLocal
                    // 已在 chatStream finally 即用即清
                    registry.unbindEffort(sessionId);
                    registry.unbindForcedSkills(sessionId);
                    // 回合收尾兜底：onError 已先写 FAILED 时被单向终态保护拦下（幂等空转）
                    if (turnId != null) {
                        turnStore.finishTurn(turnId, status, error);
                    }
                    if (lessonDistill != null && top.dddpeter.himate.db.AgentTurnStore.COMPLETED.equals(status)) {
                        lessonDistillExecutor.execute(() -> lessonDistill.distillFor(sessionId, turnId));
                    }
                });
        final Runnable self = () -> {
            // 所有权校验——本流被新流顶替后，迟到的回调不得放新流的锁/清新流状态（幂等）。
            // 超时摘除（abortStream）不摘条目：幽灵流自然收尾时仍能经此放锁并写真实终态
            if (!streamFinishers.remove(sessionId, finale)) {
                return;
            }
            finale.finish();
        };
        streamFinishers.put(sessionId, finale);
        // 轮次追踪：chatRequestTransformer 每轮（含最终作答轮）自增并经 hub 推 round 事件；
        // 收尾移除（所有权守卫已覆盖超时/顶替场景，迟到的 bump 因无注册而静默放行）。
        // roundStart 供 round_stat 计算每轮耗时（transformer 与该轮 chat 同线程顺序执行）。
        long[] roundStart = {System.nanoTime()};
        long streamStart = System.nanoTime();
        // 进行中工具的起点（id → nanoTime），onToolExecuted 时算耗时
        java.util.Map<String, Long> toolStarts = new java.util.concurrent.ConcurrentHashMap<>();
        // 本回合是否产出过任何模型输出（正文/思考/工具调用）：瞬态失败时据此区分
        // 「跑到一半断了」与「一个字都没产出就失败」——后者是模型不可达或档案配错，
        // 续跑只会以同样姿势再失败，必须硬错误交人工（2026-12-12 全端续跑风暴）
        java.util.concurrent.atomic.AtomicBoolean producedAny = new java.util.concurrent.atomic.AtomicBoolean(false);
        roundTracker.register(sessionId, round -> notifyRoundProgress(
                hub, sessionId, turnId, family, roundStart, round));
        // 链式注册整体包 try：start() 抛异常时 onError 不会再回调，必须显式收尾（见下方 catch）
        try {
        stream.onPartialResponse(token -> {
                    producedAny.set(true);
                    renewRuntimeStream(sessionId);
                    try {
                        hub.broadcastText(token);
                    } catch (Exception e) {
                        if (isClientDisconnect(e)) {
                            log.debug("SSE 客户端断开（token 推送阶段）");
                        } else {
                            log.warn("SSE 发送失败: {}", e.getMessage());
                        }
                    }
                    notifyObserver(sessionId, o -> o.onToken(token));
                })
                .onPartialThinking(thinking -> {
                    producedAny.set(true);
                    renewRuntimeStream(sessionId);
                    // 原生思考流转发（推理模型 reasoning 通道，此前被丢弃）；前端与 <think> 内联拆分并列展示
                    try {
                        hub.sendProcess("thinking", SseEvent.thinking(thinking.text()));
                    } catch (Exception ignored) {}
                    notifyObserver(sessionId, o -> o.onThinking(thinking.text()));
                })
                .beforeToolExecution(before -> {
                    producedAny.set(true);
                    renewRuntimeStream(sessionId);
                    // 工具调用开始：先在上一轮旁白后补段落分隔（多轮文本会被框架直接拼接）
                    try {
                        hub.ensureParagraphBreak();
                    } catch (Exception ignored) {}
                    notifyObserver(sessionId, o -> o.onBeforeTool());
                    // 内存簿记与落库裸跑（AgentTurnStore 内部已自带兜底日志），只包 SSE 发送：
                    // 客户端断开不能再连带跳过检查点登记（断点续跑会丢工具记录）
                    dev.langchain4j.agent.tool.ToolExecutionRequest req = before.request();
                    String id = req.id() == null ? req.name() + "-" + System.nanoTime() : req.id();
                    toolStarts.put(id, System.nanoTime());
                    try {
                        hub.sendProcess(id, SseEvent.toolCall(id, req.name(), req.arguments(),
                                roundTracker.current(sessionId)));
                    } catch (Exception ignored) {}
                    notifyObserver(sessionId, o -> o.onToolCall(id, req.name(), req.arguments(),
                            roundTracker.current(sessionId)));
                    if (turnId != null) {
                        turnStore.addPendingTool(turnId,
                                new top.dddpeter.himate.db.AgentTurnStore.PendingTool(
                                        id, req.name(), req.arguments()));
                    }
                })
                .onIntermediateResponse(resp -> {
                    // 每轮中间响应（工具轮完成、最终作答前）：该轮耗时与 token 小计，
                    // ToolTrace 按轮分组的小计展示用；token 上游未返回时缺省
                    try {
                        int round = roundTracker.current(sessionId);
                        long durationMs = (System.nanoTime() - roundStart[0]) / 1_000_000L;
                        var tu = resp.tokenUsage();
                        updateUsageAnchors(sessionId, tu);
                        addTurnTokens(sessionId, tu);
                        hub.sendProcess("round_stat", SseEvent.roundStat(round,
                                tu == null || tu.inputTokenCount() == null ? null : tu.inputTokenCount().longValue(),
                                tu == null || tu.outputTokenCount() == null ? null : tu.outputTokenCount().longValue(),
                                durationMs));
                    } catch (Exception ignored) {}
                })
                .onToolExecuted(toolExecution -> {
                    renewRuntimeStream(sessionId);
                    // 工具调用结束：耗时 + 预算进度（含轮数）随结果下发
                    dev.langchain4j.agent.tool.ToolExecutionRequest req = toolExecution.request();
                    String id = req.id() == null ? req.name() : req.id();
                    Long start = toolStarts.remove(id);
                    Long durationMs = start == null ? null : (System.nanoTime() - start) / 1_000_000L;
                    String result = toolExecution.result();
                    // hook 改写生效参数随结果带回（SSE 工具卡三读者一致；未命中即原参）
                    try {
                        hub.sendProcess(id, SseEvent.toolResult(id, req.name(), result, durationMs,
                                hooks.rewriteLookup(sessionId, req.id())));
                    } catch (Exception ignored) {}
                    notifyObserver(sessionId, o -> o.onToolResult(id, req.name(), result, durationMs));
                    emitToolProgress(hub, sessionId, family);
                    if (turnId != null) {
                        turnStore.removePendingTool(turnId, req.name());
                    }
                    // 任务清单透出（PLAN-TODO-VISUALIZATION）：todoWrite 落库成功后读回全量清单发 todo 事件，
                    // 传 [] 清空时也发；实际注册名是方法名 todoWrite（todo_write 是文档口径，兼容双名；
                    // Task 是 TodoTools 里的兼容工具——带 todos 时走清单语义需发事件，走侦察语义则不涉及清单）
                    // submitPlan（PLAN-AUTO-PLAN-EXECUTE）：计划里的执行清单落库后同样读回发事件
                    if ("todoWrite".equals(req.name()) || "todo_write".equals(req.name())
                            || "submitPlan".equals(req.name())
                            || ("Task".equals(req.name()) && result != null && result.startsWith("任务清单"))) {
                        emitTodoEvent(hub, sessionId);
                    }
                    // 场景信封：工具输出含 {"scene":{...}} 即发 scene 事件（通用协议，
                    // 与工具名解耦；经 hub 广播，观看窗口同步渲染卡片）
                    try {
                        emitSceneEvent(hub, toolExecution.result());
                    } catch (Exception ignored) {}
                })
                .onCompleteResponse(resp ->
                        finishComplete(hub, ref, sessionId, resp, streamStart, turnId,
                                autoResumeSegment, keepInterjections, rtEntry, self))
                .onError(err -> {
                    // 收尾期标记前置（终态 error 发出前）：此后插话一律 NO_ACTIVE_STREAM 落回排队；预算耗尽保留队列供续跑注入不受影响
                    markClosingQuietly(rtEntry);
                    try {
                        String raw = err.getMessage() == null ? "" : err.getMessage();
                        boolean paramError = top.dddpeter.himate.llm.MessageSanitizer.isMessageParamError(err);
                        boolean budgetExhausted = top.dddpeter.himate.llm.MessageSanitizer.isRoundTripExhausted(err);
                        boolean userStopped = isUserStopped(err);
                        // provider 判上下文超限（窗口装不下）：与序列畸形不同，修序列无用，
                        // 只能压缩记忆后重发（pi 的 overflow 恢复口径）
                        boolean contextOverflow = !userStopped
                                && top.dddpeter.himate.llm.MessageSanitizer.isContextOverflow(err);
                        if (contextOverflow) {
                            markOverflowQuietly(sessionId);
                        }
                        if (userStopped) {
                            // 真停止：工具边界自杀抵达这里——回合 INTERRUPTED（非 FAILED），锁经 self.run()
                            // 立即释放（收尾器 detach+release 正常走），不做 autoResume、不保留插话队列。
                            // 与 start() 同步抛出路径共用同一收口（finishUserStopped）。
                            finishUserStopped(sessionId, turnId, rtEntry, "工具边界自杀·onError");
                        } else if (paramError) {
                            // 消息序列被拒：先修复记忆里残留的畸形序列（未回应 tool_calls 等），
                            // 否则脏序列会在后续每一轮复发，会话就此卡死
                            try {
                                boolean repaired = registry.sanitizeSessionMemory(sessionId);
                                log.warn("消息参数类失败，会话记忆修复: sessionId={} repaired={}", sessionId, repaired);
                            } catch (Exception e) {
                                log.warn("失败后记忆修复异常: sessionId={} error={}", sessionId, e.getMessage());
                            }
                        }
                        if (!userStopped) {
                            log.error("流式调用失败: sessionId={} type={} msg={}",
                                    sessionId, err.getClass().getName(),
                                    raw.length() > 1000 ? raw.substring(0, 1000) + "…" : raw, err);
                        }
                        // userStopped：终态已直写 turnStore（评审 P1-4：hub 死发送已删），不走通用错误分支
                        if (!userStopped && contextOverflow) {
                            sendContextOverflow(hub, sessionId, turnId, autoResumeSegment, keepInterjections, raw);
                        } else if (!userStopped && isRepeatLoopAborted(err)) {
                            sendRepeatLoopAborted(hub, sessionId, turnId, keepInterjections);
                        } else if (!userStopped && budgetExhausted) {
                            // 预算耗尽 ≠ 故障：超限检查在循环顶部，最后一轮的工具结果已完整落记忆
                            //（序列无悬挂）——进度全在，续跑即接。保留插话队列供续跑消化；
                            // autoResume 随载荷下发，前端据此决定自动补发「继续」还是提示手动。
                            // resumeGoal：本回合的任务链目标随载荷下发，前端自动续跑时发
                            //「继续当前任务：<goal>」而非裸「继续」——模型在上下文里直接看得见目标
                            //（时间线图事故：裸「继续」让 turn2 把绘图目标漂移成文档摘要报告）
                            keepInterjections.set(true);
                            int rounds = roundTracker.current(sessionId);
                            String msg = "本轮工具轮数预算已用完（" + rounds + " 轮）。已完成进度已保留，发送「继续」可在现有基础上接着做。";
                            java.util.Map<String, Object> extras = autoResumeExtras(turnId);
                            extras.put("rounds", rounds);
                            extras.put("roundsMax", tuningSettings.roundTripsFor(family));
                            hub.send(SseEvent.error(msg, "BUDGET_EXHAUSTED", raw, extras));
                            notifyObserverFinal(sessionId, null, "BUDGET_EXHAUSTED", msg);
                            scheduleBackendAutoResume(sessionId, turnId, family, autoResumeSegment);
                        } else if (!userStopped) {
                            if (isTransientStreamError(err)) {
                                // 零产出（首包前就失败）不给续跑：模型不可达/档案配错，重试只会
                                // 让前端连发多段「继续当前任务」（2026-12-12 全端续跑风暴）
                                sendTransientOrUnreachable(hub, sessionId, turnId, raw,
                                        producedAny.get(), keepInterjections);
                            } else {
                                String msg = paramError
                                        ? "模型拒绝了本次请求的消息序列（已自动修复并重试仍失败），可点击重试或新开会话。"
                                        : (raw.isBlank() ? err.getClass().getSimpleName() + "，请稍后重试" : raw);
                                String code = paramError ? "UPSTREAM_PARAM_ERROR" : "UPSTREAM_FAIL";
                                hub.send(SseEvent.error(msg, code, raw));
                                notifyObserverFinal(sessionId, null, code, msg);
                            }
                        }
                        // 先落终态（userStopped 已写 INTERRUPTED；其余写 FAILED）再走收尾器
                        // （收尾的 COMPLETED 兕底被单向终态拦下，不会覆盖）
                        if (turnId != null && !userStopped) {
                            turnStore.finishTurn(turnId, top.dddpeter.himate.db.AgentTurnStore.FAILED, raw);
                        }
                    } catch (Exception ignored) {}
                    self.run();
                })
                .start();
        } catch (Exception e) {
            // 用户停止：TokenStream.start() 会在工具轮次同步抛出（AiServiceStreamingResponseHandler
            // 在 onCompleteResponse 里执行工具，异常直穿 start 栈，不走 onError 回调）——这是停止
            // 的正常抵达路径之一，必须与 onError 的 userStopped 分支同口径收口（2026-12-24 实测）。
            if (isUserStopped(e)) {
                finishUserStopped(sessionId, turnId, rtEntry, "工具边界自杀·start 同步抛");
                self.run();
                return;
            }
            // start() 失败（如模型客户端构建异常）：onError 不会再回调，走显式收尾
            // ——否则锁与 hub 永久悬挂、回合永远 RUNNING
            log.error("流启动失败: sessionId={}", sessionId, e);
            markClosingQuietly(rtEntry); // 终态前置标记（PLAN-INTERJECT-TAIL-QUEUE）
            try {
                hub.send(SseEvent.error("流启动失败：" + e.getMessage(), "INTERNAL", String.valueOf(e)));
                hub.send(SseEvent.done(sessionId));
            } catch (Exception ignored) {}
            notifyObserverFinal(sessionId, null, "INTERNAL", "流启动失败：" + e.getMessage());
            if (turnId != null) {
                turnStore.finishTurn(turnId, top.dddpeter.himate.db.AgentTurnStore.FAILED, String.valueOf(e));
            }
            self.run();
        }
    }

    /** 收尾期标记前置（PLAN-INTERJECT-TAIL-QUEUE）：终态事件发送前置位 closing；rtEntry 快照可能为 null。 */
    static void markClosingQuietly(RuntimeEntry entry) {
        if (entry != null) {
            entry.markClosing();
        }
    }

    /**
     * 用户停止的统一收口（两条抵达路径共用）：工具边界自杀经 {@code onError} 回调，
     * 或经 {@code TokenStream.start()} 同步抛出。语义固定为——日志 warn（不是 error，
     * 用户主动停止不是故障）、回合 INTERRUPTED（不是 FAILED）、立即放锁、不 autoResume、
     * 不向前端发 error 事件、不保留插话队列。「继续」走断点续跑。
     */
    private void finishUserStopped(String sessionId, String turnId, RuntimeEntry rtEntry, String where) {
        log.warn("回合因用户停止终止（{}）: sessionId={} turnId={}", where, sessionId, turnId);
        markClosingQuietly(rtEntry);
        stopSignals.clear(sessionId);
        // 用户停止时模型未出 AiMessage，直注的图片 base64 不会走 stripImageParts 正常回收
        // ——钉在 UserMessage 里跨轮重放必然超窗（1261 实证）。此处兜底回收
        evictImagesAfterStop(sessionId);
        // 渠道观察者终态（cancelStream 的 USER_STOPPED 通常先到，此处幂等空转）
        notifyObserverFinal(sessionId, null, "USER_STOPPED", null);
        if (turnId != null) {
            turnStore.finishTurn(turnId, top.dddpeter.himate.db.AgentTurnStore.INTERRUPTED, null);
        }
    }

    /**
     * 上下文超限收口（pi 式 overflow 恢复：压缩一次 + 重试一次）。
     *
     * <p>记忆已由 {@link AssistantRegistry#markContextOverflow} 置强制压缩信号，下一次请求
     * 的 {@code add} 会先折叠再发模型。首次段直接按自动续跑链路补发「继续当前任务」，
     * 续跑段再超限说明压缩后仍装不下——只报错不再自动续（避免无限重试烧钱）。
     */
    private void sendContextOverflow(StreamHub hub, String sessionId, String turnId,
                                     Integer autoResumeSegment,
                                     java.util.concurrent.atomic.AtomicBoolean keepInterjections,
                                     String raw) {
        if (autoResumeSegment == null) {
            keepInterjections.set(true);
            String msg = "上下文超出模型窗口，正在压缩会话记忆后自动继续。";
            hub.send(SseEvent.error(msg, "CONTEXT_OVERFLOW", raw, autoResumeExtras(turnId)));
            notifyObserverFinal(sessionId, null, "CONTEXT_OVERFLOW", msg);
        } else {
            String msg = "上下文仍超出模型窗口（压缩后再次超限），"
                    + "建议新开会话或切换到更大窗口的模型档案。";
            hub.send(SseEvent.error(msg, "CONTEXT_OVERFLOW", raw));
            notifyObserverFinal(sessionId, null, "CONTEXT_OVERFLOW", msg);
        }
    }

    /**
     * 瞬态失败收口（超时/断连/5xx）：按「本回合是否产出过模型输出」分流。
     *
     * <p>有产出说明只是中途抖动，进度已落记忆，走自动续跑（同 BUDGET_EXHAUSTED）是对的；
     * 零产出说明模型不可达或档案配错（首包前就失败），续跑只会以同样姿势再失败，还必须
     * 每段写一条「继续当前任务」气泡进历史——表现为聊天窗口自己无限重试（2026-12-12
     * 全端续跑风暴：模型不可用时每端连发 20 段、退避封顶 30s，像永不停）。这类失败
     * 下发不带 autoResume 的硬错误，由用户检查模型服务与档案后手动重试。
     *
     * @param producedAny 本回合是否已收到过正文/思考/工具调用
     */
    private void sendTransientOrUnreachable(StreamHub hub, String sessionId, String turnId, String raw,
                                            boolean producedAny,
                                            java.util.concurrent.atomic.AtomicBoolean keepInterjections) {
        String msg;
        String code;
        java.util.Map<String, Object> extras = null;
        if (producedAny) {
            keepInterjections.set(true);
            msg = "模型服务暂时无响应（超时/断连），已完成进度已保留。";
            code = "UPSTREAM_TRANSIENT";
            extras = autoResumeExtras(turnId);
        } else {
            msg = "模型服务不可用：本轮没有收到任何模型输出（连接失败或模型档案配置有误）。"
                    + "请检查模型服务与档案设置后手动重试。";
            code = "UPSTREAM_UNREACHABLE";
        }
        hub.send(SseEvent.error(msg, code, raw, extras));
        notifyObserverFinal(sessionId, null, code, msg);
    }

    /**
     * 用户停止后兜底回收直注图片 base64：正常轮次由 stripImageParts 在模型出 AiMessage 后
     * 回收，停止路径没有 AiMessage，base64 会钉在 UserMessage 里跨轮重放——文本计价/小窗口
     * 网关必超窗（2026-12-13 图片理解1 会话 1261 实证）。path 标签在 TextContent 里并存，
     * 模型可凭 loadImage 重看。
     */
    private void evictImagesAfterStop(String sessionId) {
        try {
            int evicted = registry.evictSessionImageParts(sessionId);
            if (evicted > 0) {
                log.info("用户停止后回收直注图片 base64: sessionId={} evicted={}", sessionId, evicted);
            }
        } catch (Exception e) {
            log.warn("停止后图片回收失败: sessionId={} error={}", sessionId, e.getMessage());
        }
    }

    /** provider 报上下文超限后置强制压缩信号（失败仅告警，不影响收尾流程）。 */
    private void markOverflowQuietly(String sessionId) {
        try {
            registry.markContextOverflow(sessionId);
        } catch (Exception e) {
            log.warn("上下文超限标记失败: sessionId={} error={}", sessionId, e.getMessage());
        }
    }

    /**
     * 用户停止判定：工具边界抛出的 {@link UserStoppedException} 经 langchain4j
     * Future.get 包装后 cause 链上必然可达本类型。按类名匹配（与 isTransientStreamError
     * 同口径，避免对异常类型的编译期耦合）。
     */
    static boolean isUserStopped(Throwable err) {
        for (Throwable t = err; t != null; t = t.getCause()) {
            if (t instanceof UserStoppedException || t.getClass().getName().endsWith("UserStoppedException")) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /**
     * 工具重复调用死循环熔断升级判定：{@code ToolRepetitionGuard} 放弃引导后抛出的
     * {@link top.dddpeter.himate.llm.ToolLoopAbortedError}（Error 穿透 langchain4j 的
     * catch(Exception) 抵达 onError，途中可能被包装）。按类名后缀 + cause 链匹配，
     * 与 {@link #isUserStopped} 同口径。
     */
    static boolean isRepeatLoopAborted(Throwable err) {
        for (Throwable t = err; t != null; t = t.getCause()) {
            if (t instanceof top.dddpeter.himate.llm.ToolLoopAbortedError
                    || t.getClass().getName().endsWith("ToolLoopAbortedError")) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /**
     * 熔断升级终止的流式收口：ToolRepetitionGuard 引导给足后模型仍原样重发，守卫抛
     * {@link top.dddpeter.himate.llm.ToolLoopAbortedError} 穿透 agent 循环抵达 onError。
     * 同 BUDGET_EXHAUSTED 口径——最后一轮工具结果已完整落记忆，进度全在；但不给
     * autoResume 载荷：自动续跑会原任务重跑再撞同一死循环（拦截-终止-续跑空转打转），
     * 让用户知晓后手动「继续」。
     */
    private void sendRepeatLoopAborted(StreamHub hub, String sessionId, String turnId,
                                       java.util.concurrent.atomic.AtomicBoolean keepInterjections) {
        keepInterjections.set(true);
        String msg = "检测到工具重复调用死循环，已强制终止本回合。已完成进度已保留，发送「继续」可接着做。";
        log.warn("回合因工具重复调用死循环熔断终止: sessionId={} turnId={}", sessionId, turnId);
        hub.send(SseEvent.error(msg, "REPEAT_LOOP_ABORTED", null, null));
        notifyObserverFinal(sessionId, null, "REPEAT_LOOP_ABORTED", msg);
    }

    /** 活跃回合的任务链目标（压缩摘要注入用；无活跃回合返回 null）。 */
    private String activeTaskGoalOf(String sessionId) {
        var t = turnStore.findActiveBySession(sessionId);
        if (t == null) {
            return null;
        }
        return t.taskGoal() == null || t.taskGoal().isBlank() ? t.userMessage() : t.taskGoal();
    }

    /**
     * 轮次回调（原 streamToken 内联，抽出令其不超 Checkstyle 方法行数上限）：round 事件
     * 推送 + 预算水位提醒（过半/八成，PLAN-CONTEXT-ANCHOR L5）+ 回合落盘轮数更新。
     */
    private void notifyRoundProgress(StreamHub hub, String sessionId, String turnId,
            String family, long[] roundStart, int round) {
        roundStart[0] = System.nanoTime();
        try {
            hub.sendProcess("round", SseEvent.round(round));
        } catch (Exception ignored) {}
        notifyObserver(sessionId, o -> o.onRound(round));
        if (turnId != null) {
            turnStore.updateRounds(turnId, round);
        }
        // 轮数过半/八成提醒（PLAN-CONTEXT-ANCHOR L5）：预算此前对模型完全不可见，
        // 是「把资料读全」式失控烧预算的成因之一（时间线图事故 81 轮全在 readFile）。
        // 经顶栏提示让用户看得见水位；模型侧的收敛指令走系统提示词与任务锚点。
        int maxRounds = tuningSettings.roundTripsFor(family);
        if (round == Math.max(1, maxRounds / 2) || round == Math.max(1, maxRounds * 4 / 5)) {
            try {
                hub.send(SseEvent.of("notice", java.util.Map.of(
                        "type", round == maxRounds * 4 / 5 ? "budget_low" : "budget_half",
                        "round", round, "roundsMax", maxRounds)));
            } catch (Exception ignored) {}
        }
    }

    /**
     * 瞬态流式故障判定：超时/断连/上游 5xx-429 一类「重试有意义」的错误。这类错误不该把
     * 回合打成死错误卡——进度已完整落记忆，走自动续跑链路接着做（UPSTREAM_TRANSIENT）。
     * 参数类错误（isMessageParamError）与预算耗尽另有专路，不进本判定。
     * 委托 {@link MessageSanitizer#isTransientError}（单一事实源，与 LLM 装饰器层的瞬态重试共用）。
     */
    static boolean isTransientStreamError(Throwable err) {
        return top.dddpeter.himate.llm.MessageSanitizer.isTransientError(err);
    }

    /**
     * 注入真实用量锚点（拆分口径）：压力锚 = input+output（压缩/降级触发，cache 不加
     * ——cached 是 input 子集）；展示锚 = input-only（上下文占用展示，output 不计入
     * 水位——计入会把「贴窗 input + 大 output」显示成必然超 100%）。用量缺失不动旧值。
     */
    private void updateUsageAnchors(String sessionId, dev.langchain4j.model.output.TokenUsage tu) {
        if (tu == null || tu.inputTokenCount() == null || tu.outputTokenCount() == null) {
            return;
        }
        registry.updateRealUsage(sessionId,
                tu.inputTokenCount().longValue() + tu.outputTokenCount().longValue(),
                tu.inputTokenCount().longValue());
    }

    /** 本回合累计 token 累加（成本口径，各跳 input+output）：用量缺失跳过。 */
    private void addTurnTokens(String sessionId, dev.langchain4j.model.output.TokenUsage tu) {
        long total = tokenTotal(tu);
        if (total > 0) {
            roundTracker.addTokens(sessionId, total);
        }
    }

    /** 用量的 input+output 总量（成本口径）；任一缺失返回 0 表示「未知不累加」。 */
    private static long tokenTotal(dev.langchain4j.model.output.TokenUsage tu) {
        if (tu == null || tu.inputTokenCount() == null || tu.outputTokenCount() == null) {
            return 0L;
        }
        return tu.inputTokenCount().longValue() + tu.outputTokenCount().longValue();
    }

    /**
     * 终答用量落地。有工具轮时终答 tokenUsage 是本回合各跳累加（LangChain4j 多轮聚合；35 跳回合
     * 实测 = 2.6M，末跳真实 input 仅 130K）：①不能当「最后一跳」写进展示锚——占用会显示成累计量
     * 必然超窗，展示锚保持 onIntermediateResponse 已写入的末跳值；②不能再整额累加成本——前 N-1 跳
     * 已累计，整额再加会翻倍（实测 35 跳回合 5.16M ≈ 真实 2.64M×2），只补终答这一跳的差额。
     */
    private void applyFinalUsage(String sessionId, dev.langchain4j.model.output.TokenUsage finalUsage, int rounds) {
        if (finalUsageRefreshesAnchor(rounds)) {
            updateUsageAnchors(sessionId, finalUsage);
        }
        long delta = finalUsageDelta(finalUsage, rounds, roundTracker.turnTokens(sessionId));
        if (delta > 0) {
            roundTracker.addTokens(sessionId, delta);
        }
    }

    /**
     * 终答用量是否可刷新展示锚：仅单跳回合可以。多跳回合的终答 tokenUsage 是本回合各跳累加，
     * 当「最后一跳」写入会把占用显示成累计量必然超窗（实测 35 跳回合 2.6M vs 末跳 130K）；
     * 展示锚保持 onIntermediateResponse 已按跳写入的真实末跳值。
     */
    static boolean finalUsageRefreshesAnchor(int rounds) {
        return rounds <= 1;
    }

    /**
     * 终答应补进回合累计的成本量：单跳回合补全额；多跳回合只补「终答累加 − 已累加」的差额
     * （网关不回用量或已累加≥终答时为 0，宁少勿多——成本低估可接受，翻倍不可接受）。
     */
    static long finalUsageDelta(dev.langchain4j.model.output.TokenUsage finalUsage, int rounds, long already) {
        long total = tokenTotal(finalUsage);
        if (total <= 0) {
            return 0L;
        }
        return rounds <= 1 ? total : Math.max(0L, total - already);
    }

    /**
     * 回合用量出口：SSE 下发 + 渠道观察者落地（模型/推理强度/↑↓token/缓存/上下文——封卡 footer 用）。
     * 全程吞异常（用量展示失败不影响回合收尾）。
     */
    private void emitUsage(StreamHub hub, ProfileRef ref, String sessionId,
            dev.langchain4j.model.chat.response.ChatResponse resp, long totalMs, int rounds) {
        try {
            // 终答到达即以它的真实用量刷新锚点：锚点是会话共用的一格，意图分类/标题等辅助小调用
            // 跑在会话线程上会写入几百 token 的小用量，而主对话只在工具轮更新——纯聊天回合
            // （无工具轮）会停在辅助调用的数字上，占用显示成接近 0
            applyFinalUsage(sessionId, resp.tokenUsage(), rounds);
            java.util.Map<String, Object> usage = usagePayload(ref, resp, registry.contextTokens(sessionId),
                    rounds, totalMs, registry.effortOf(sessionId),
                    registry.contextWindowOf(sessionId));
            // 本回合累计（成本视角）：各跳 input+output 累加，与 contextTokens（占用视角，最后一跳
            // input）是两个口径——工具循环几十跳时累计远大于水位，分开显示防误读成超窗
            long turnTokens = roundTracker.turnTokens(sessionId);
            if (turnTokens > 0) {
                usage.put("turnCumulativeTokens", turnTokens);
            }
            hub.send(SseEvent.usage(usage));
            notifyObserver(sessionId, o -> o.onUsage(usage));
        } catch (Exception ignored) {}
    }

    /**
     * plan 模式计划自动存档（PLAN-PLAN-MODE-AUTOSAVE）：非 plan 档/无标记/无项目返回 null 零噪音；
     * 失败不影响收尾。hub 为 null 时（同步链路）只落盘不广播。
     */
    private void archivePlanQuietly(StreamHub hub, String sessionId, String assistantText) {
        try {
            String planPath = planArchive.archiveIfPlan(sessionId, assistantText);
            if (planPath != null && hub != null) {
                hub.send(SseEvent.planSaved(planPath));
            }
        } catch (Exception ignored) {}
    }

    /**
     * 对话主题轨迹记录（PLAN-TOPIC-TIMELINE）：只把「本轮用户消息 + 回复」交给旁路服务异步判定，
     * 立即返回——LLM 调用与落库全在独立线程，不占回合收尾时间、不改对话内容。
     * 失败静默（可视化是旁路能力，不能反过来影响主线对话）。
     */
    private void recordTopicQuietly(String sessionId, RuntimeEntry rtEntry, String assistantText) {
        try {
            topicDrift.recordAsync(sessionId, rtEntry == null ? null : rtEntry.userMessage, assistantText);
        } catch (Exception ignored) {
        }
    }

    /** 静默开启回合落盘（autoResumeSegment 用于续跑目标继承，family 供断点续跑直派）；失败返回 null（本回合不落盘，不影响对话）。 */
    private String startTurnQuietly(String sessionId, String userMessage, Integer autoResumeSegment, String family) {
        try {
            return turnStore.startTurn(sessionId, userMessage, autoResumeSegment, family);
        } catch (Exception e) {
            log.debug("回合开启落盘失败（忽略）: {}", e.getMessage());
            return null;
        }
    }

    /** 回合任务链目标（截 200）：随 BUDGET_EXHAUSTED/UPSTREAM_TRANSIENT 载荷下发，前端自动续跑据此发「继续当前任务：…」。 */
    private String resumeGoalOf(String turnId) {
        String goal = turnId == null ? null : turnStore.goalOfTurn(turnId);
        if (goal != null && goal.length() > 200) {
            goal = goal.substring(0, 200) + "…";
        }
        return goal;
    }

    /** 自动续跑载荷（autoResume + resumeGoal + resumeTurnId）：预算耗尽与瞬态失败共用。 */
    private java.util.Map<String, Object> autoResumeExtras(String turnId) {
        java.util.Map<String, Object> extras = new java.util.LinkedHashMap<>();
        extras.put("autoResume", tuningSettings.autoResumeEnabled());
        String resumeGoal = resumeGoalOf(turnId);
        if (resumeGoal != null) {
            extras.put("resumeGoal", resumeGoal);
        }
        // 精确回合锚（PLAN-SUBAGENT-MVP P2-1 阶段 B）：前端续跑请求回传此 id，服务端据此精确
        // 抢占同一回合的续跑权——不靠「最近终态回合」猜（猜错会让两个回合各被抢一次，双跑）。
        if (turnId != null) {
            extras.put("resumeTurnId", turnId);
        }
        return extras;
    }

    /** 后端续跑延迟：给前端在线时的自动补发留出先手窗口（前端先到先得，后端兜底）。 */
    static final long BACKEND_RESUME_DELAY_MS = 3_000;

    /** 后端续跑段数上限（与前端白名单同档，防无限接力）。 */
    static final int BACKEND_RESUME_MAX_SEGMENTS = 20;

    /**
     * 后端自动续跑（PLAN-SUBAGENT-MVP P2-1 阶段 A）：前端不在线（窗口关闭/进程重启）时由后端
     * 补发「继续当前任务」。三硬规则：用户叫停绝不自动重启；段数达上限记 blocker 不续；
     * 前后端靠 agent_turns.auto_resume_claimed 原子互斥（先到先得，不能靠前端约定）。
     * 延迟 {@value #BACKEND_RESUME_DELAY_MS}ms 再抢——前端在线时通常已先手，后端抢不到即作废。
     */
    private void scheduleBackendAutoResume(String sessionId, String turnId, String family, Integer segment) {
        if (!tuningSettings.autoResumeEnabled()) {
            return;
        }
        scheduleBackendAutoResume(sessionId, turnId, family, segment, resumeMessageOf(resumeGoalOf(turnId)));
    }

    /**
     * 带自定义续跑消息的重载（完成闸门用）：消息由调用方给（带未完成项明细），不受 auto-resume
     * 开关约束——闸门自带开关。段数上限、用户叫停作废、原子互斥与上面一致。
     */
    private void scheduleBackendAutoResume(String sessionId, String turnId, String family, Integer segment,
                                           String message) {
        int next = nextResumeSegment(segment);
        if (next > BACKEND_RESUME_MAX_SEGMENTS) {
            log.warn("后端续跑达段数上限（{}），停手交人工: sessionId={}", BACKEND_RESUME_MAX_SEGMENTS, sessionId);
            turnStore.markResumeBlocker(turnId,
                    "段数达上限 " + BACKEND_RESUME_MAX_SEGMENTS + "，停手交人工");
            return;
        }
        java.util.concurrent.ScheduledExecutorService exec = backendResumeExecutor();
        exec.schedule(() -> {
            try {
                if (stoppedTurns.containsKey(sessionId)) {
                    log.info("用户已叫停，后端续跑作废: sessionId={}", sessionId);
                    turnStore.markResumeBlocker(turnId, "用户已叫停，续跑作废");
                    return;
                }
                if (!turnStore.claimAutoResume(turnId)) {
                    log.info("续跑已被前端抢占，后端作废: sessionId={} turnId={}", sessionId, turnId);
                    return;
                }
                ChatRequest req = new ChatRequest();
                req.setSessionId(sessionId);
                req.setMessage(message);
                req.setAutoResumeSegment(next);
                req.setForceSimpleChat(true);
                log.info("后端自动续跑第 {} 段: sessionId={}", next, sessionId);
                INTERNAL_AUTO_RESUME.set(Boolean.TRUE);
                try {
                    chatStreamObserved(req, new StreamCardObserver() {
                    @Override
                    public void onToken(String token) {
                    }

                    @Override
                    public void onThinking(String text) {
                    }

                    @Override
                    public void onBeforeTool() {
                    }

                    @Override
                    public void onToolCall(String id, String name, String args, int round) {
                    }

                    @Override
                    public void onToolResult(String id, String name, String output, Long durationMs) {
                    }

                    @Override
                    public void onRound(int round) {
                    }

                    @Override
                    public void onUsage(java.util.Map<String, Object> usage) {
                    }

                    @Override
                    public void onConfirmRequired(String confirmId, String description, String kind) {
                    }

                    @Override
                    public void onFinal(String fullText, String code, String msg) {
                        if (code != null) {
                            log.warn("后端续跑第 {} 段收口异常 code={}: {}", next, code, msg);
                        }
                    }
                }, "backend-resume");
                } finally {
                    INTERNAL_AUTO_RESUME.remove();
                }
            } catch (Exception e) {
                log.warn("后端续跑第 {} 段派发失败: sessionId={} {}", next, sessionId, e.getMessage());
            }
        }, BACKEND_RESUME_DELAY_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    /** 续跑段号推进（纯函数，供单测）：null/0 视为首段。 */
    static int nextResumeSegment(Integer current) {
        return (current == null ? 0 : current) + 1;
    }

    /** 续跑消息构造（纯函数，供单测）：有目标带目标，无目标退化为「继续」。 */
    static String resumeMessageOf(String goal) {
        if (goal == null || goal.isBlank()) {
            return "继续";
        }
        return "继续当前任务：" + goal;
    }

    /** 后端续跑定时器（守护线程；懒建，进程级单例）。 */
    private volatile java.util.concurrent.ScheduledExecutorService backendResumeExecutor;

    private java.util.concurrent.ScheduledExecutorService backendResumeExecutor() {
        java.util.concurrent.ScheduledExecutorService exec = backendResumeExecutor;
        if (exec == null) {
            synchronized (this) {
                exec = backendResumeExecutor;
                if (exec == null) {
                    exec = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "backend-auto-resume");
                        t.setDaemon(true);
                        return t;
                    });
                    backendResumeExecutor = exec;
                }
            }
        }
        return exec;
    }

    /**
     * 从完成响应提取本轮 token 用量（多轮工具调用由框架累加）。
     * 模型名取响应元数据，缺省回退档案配置；缓存 token 按协议取
     * OpenAI inputTokensDetails.cachedTokens / Anthropic cacheReadInputTokens。
     * contextTokens 是会话记忆当前窗口的估算体量——inputTokens 是一轮内各次调用的累计值，
     * 带 agentic 轮次时会远大于真实上下文，顶栏"上下文占用"只能按 contextTokens 算。
     * rounds 是本次回复的 agent 轮数（>0 时携带；完成时的权威值，兜底迟到接入的观看窗口）。
     * durationMs 是整条流（首轮请求到完成）的总耗时。
     */
    static java.util.Map<String, Object> usagePayload(ProfileRef ref,
            dev.langchain4j.model.chat.response.ChatResponse resp, int contextTokens, int rounds, long durationMs,
            String reasoningEffort) {
        return usagePayload(ref, resp, contextTokens, rounds, durationMs, reasoningEffort, null);
    }

    /**
     * 同上，但窗口分母可显式传入（复评 M2：现读会话当前档案，与压缩阈值同源）。
     * contextWindow 为 null 时按请求入口档案取值（旧口径，仅供无会话上下文的调用方/单测）。
     */
    static java.util.Map<String, Object> usagePayload(ProfileRef ref,
            dev.langchain4j.model.chat.response.ChatResponse resp, int contextTokens, int rounds, long durationMs,
            String reasoningEffort, Long contextWindow) {
        java.util.Map<String, Object> data = new java.util.LinkedHashMap<>();
        String model = resp.modelName();
        if (model == null || model.isBlank()) {
            top.dddpeter.himate.model.ModelProfile p = ref.profile();
            model = p != null && p.getModel() != null ? p.getModel() : "default";
        }
        data.put("model", model);
        // 提供商标识（聊天气泡徽章用；env 默认 demo 无档案时不带，前端优雅降级）
        top.dddpeter.himate.model.ModelProfile profileMeta = ref.profile();
        if (profileMeta != null && profileMeta.getProviderName() != null
                && !profileMeta.getProviderName().isBlank()) {
            data.put("provider", profileMeta.getProviderName());
            if (profileMeta.getProviderColor() != null && !profileMeta.getProviderColor().isBlank()) {
                data.put("providerColor", profileMeta.getProviderColor());
            }
        }
        // 推理强度档位（minimal/low/medium/high；空=模型默认）——渠道卡片 footer 展示用
        if (reasoningEffort != null && !reasoningEffort.isBlank()) {
            data.put("reasoningEffort", reasoningEffort);
        }
        if (contextTokens > 0) {
            data.put("contextTokens", contextTokens);
        }
        // 档案窗口缺失/非正时下发压缩兜底窗口（PLAN-CONTEXT-RING-OVER-100）：
        // 与 AutoCompactingChatMemory 压缩阈值同源，前端分母不再拍脑袋 128K 假超
        top.dddpeter.himate.model.ModelProfile winProfile = ref.profile();
        long window;
        if (contextWindow != null && contextWindow > 0) {
            window = contextWindow;
        } else if (winProfile == null || winProfile.getContextWindow() == null
                || winProfile.getContextWindow() <= 0) {
            window = top.dddpeter.himate.memory.AutoCompactingChatMemory.FALLBACK_CONTEXT_WINDOW;
        } else {
            window = winProfile.getContextWindow();
        }
        data.put("contextWindow", window);
        if (rounds > 0) {
            data.put("rounds", rounds);
        }
        if (durationMs > 0) {
            data.put("durationMs", durationMs);
        }
        dev.langchain4j.model.output.TokenUsage usage = resp.tokenUsage();
        if (usage == null) {
            return data;
        }
        data.put("inputTokens", usage.inputTokenCount());
        data.put("outputTokens", usage.outputTokenCount());
        Long cached = null;
        if (usage instanceof dev.langchain4j.model.openai.OpenAiTokenUsage openai
                && openai.inputTokensDetails() != null) {
            cached = openai.inputTokensDetails().cachedTokens() == null ? null
                    : openai.inputTokensDetails().cachedTokens().longValue();
        } else if (usage instanceof dev.langchain4j.model.anthropic.AnthropicTokenUsage anthropic) {
            cached = anthropic.cacheReadInputTokens() == null ? null
                    : anthropic.cacheReadInputTokens().longValue();
        }
        if (cached != null) {
            data.put("cachedTokens", cached);
        }
        return data;
    }

    // ======================== 意图识别（语义优先，规则只做否决/兜底） ========================

    /** 图片生成意图关键词。
     *  2026-12-12 起<b>不再</b>用于路由直判（旧实现命中即生图，docker image / 绘制折线图 /
     *  怎么换头像 全被烧图），只在语义分类器不可用时作兜底，见 {@link #fallbackMediaKind}。 */
    private static final List<String> IMAGE_KEYS = List.of(
            "生成图片", "生成图", "画图", "画一", "画个", "画张", "画只", "帮我画", "给我画",
            "来一张", "来张", "一张图", "配图", "插画", "海报", "头像", "壁纸", "绘制",
            "image", "draw", "paint");

    /**
     * 结构图关键词：命中即视为「分析 + 绘制结构图」任务，不走文生图链路（否决类规则，
     * 仍参与路由——这是少数"语义上就是画图，但必须交代码绘制"的确定性场景）。
     * 事故案例：「画一张线框图准确描述我们这个软件的架构」命中"画一"进媒体链路，
     * 生图提示词润色器反问架构细节，整段问句被当描述喂给文生图，产出废图。
     * 2026-12-06 二连事故（会话 1796541903871-st3cmj）：「现在画一张技术图，说明本软件
     * 的完整的开发历程」——"技术图"不在词表，润色器编出通用软件生命周期图（v0.1/v1.0/v2.0
     * 全是幻觉版本号，文生图不可能知道本仓库 git 历史）；随后「试试使用svg再画一张」——
     * "svg"不在词表，润色器把 svg 当美术风格，画出山间湖景风景画，答非所问两连击。
     * 补"技术图/示意图/svg"：svg 是代码绘图信号（本会话上文即以 writeFile 落盘 SVG），
     * 代价是「svg 格式插画」也走 chat——agent 手写真 SVG 反而更符合预期。
     * 2026-12-12 补折线图/柱状图/饼图等统计图表：它们同样该由 matplotlib/echarts 代码绘制，
     * 而不是交给文生图画一张"看着像图表"的废图。
     */
    private static final List<String> DIAGRAM_KEYS = List.of(
            "线框图", "架构图", "流程图", "时序图", "顺序图", "类图", "用例图", "状态图",
            "组件图", "部署图", "泳道图", "拓扑图", "结构图", "框图", "思维导图", "脑图",
            "鱼骨图", "甘特图", "er图", "uml", "mermaid", "线框", "原型图",
            "技术图", "示意图", "svg",
            "折线图", "柱状图", "条形图", "饼图", "散点图", "雷达图", "面积图", "热力图");

    /** 同时命中画图词与结构图词 → chat 链路绘制（包内可见供单测）。 */
    static boolean isStructureDiagramRequest(String msg) {
        return msg != null && containsAny(msg, IMAGE_KEYS) && containsAny(msg, DIAGRAM_KEYS);
    }

    /**
     * 强配置线索：具体技术标识（密钥形态、URL、字段名），出现即说明用户在指定 provider，
     * 无需再配动作词。刻意不认「key」裸词——「键盘」「hotkey」会误伤。
     */
    private static final List<String> PROVIDER_CONFIG_STRONG_KEYS = List.of(
            "sk-", "api_key", "api key", "apikey", "bearer", "secret",
            "https://", "http://", "base_url", "base url", "endpoint");

    /** 弱配置线索：自然语言泛称，单靠它可能是纯问答（「网关是什么原理」），需配动作词。 */
    private static final List<String> PROVIDER_CONFIG_WEAK_KEYS = List.of(
            "密钥", "凭证", "凭据", "网关", "接口地址", "模型名");

    /** 生图模型全名形态（vendor/model 或 ␣-…-lite/flash/pro 这类端点名）：属强线索。 */
    private static final java.util.regex.Pattern MODEL_ID_PATTERN = java.util.regex.Pattern
            .compile("[a-z0-9][a-z0-9._-]*/[a-z0-9][a-z0-9._-]{2,}"
                    + "|[a-z0-9][a-z0-9._-]*-(?:lite|flash|pro|plus|turbo|v\\d+[\\d.]*)\\b");

    /** 配置动作词：要系统「改用/配置/接入」某个 provider 的表达。 */
    private static final List<String> PROVIDER_CONFIG_VERBS = List.of(
            "用这个", "用我给的", "使用这个", "换成", "改成", "配置", "接入", "接一下",
            "试试", "试一下", "调用这个");

    /**
     * 消息里是否在<b>指定媒体 provider 配置</b>（包内可见供单测）。
     *
     * <p>事故（2026-12-25）：用户贴出 SenseNova Key、`sensenova/sensenova-u1.6-lite` 与
     * `https://hqai-gw-uat.e-hqins.com/openai/v1` 说「用这个模型生成图片试试」——语义分类器
     * 看到「生成图片」判 image，媒体链路拿库里那个默认 provider 烧了一张图，用户给的凭证/网关
     * 一个字都没进请求。用户真正要的是「让系统切到这个 provider」，而 provider 只能在
     * 「设置 → 媒体」改，对话里没有任何工具能改它——硬走媒体链路等于骗人。
     *
     * <p>判据 = （强线索 OR 弱线索+配置动作词）AND 生成动作。强线索是具体技术标识，
     * 出现即表明在指定配置；弱线索是泛称，需动作词才能与「网关是什么原理」这类问答区分。
     */
    static boolean isProviderConfigRequest(String msg) {
        if (msg == null || msg.isBlank()) {
            return false;
        }
        String lower = msg.toLowerCase(java.util.Locale.ROOT);
        boolean strongCue = containsRaw(lower, PROVIDER_CONFIG_STRONG_KEYS)
                || MODEL_ID_PATTERN.matcher(lower).find();
        boolean weakCue = !strongCue && containsRaw(lower, PROVIDER_CONFIG_WEAK_KEYS)
                && containsRaw(lower, PROVIDER_CONFIG_VERBS);
        if (!strongCue && !weakCue) {
            return false;
        }
        return containsRaw(lower, IMAGE_KEYS) || containsRaw(lower, SPEECH_KEYS)
                || containsRaw(lower, PPT_KEYS) || containsRaw(lower, GENERATION_VERB_KEYS);
    }

    /** 生成动作泛词（配置请求里常不写具体媒体类型，只说「生成/出图」）。 */
    private static final List<String> GENERATION_VERB_KEYS = List.of(
            "生成", "出图", "画一张", "做一张", "来一张");

    /**
     * 文件操作排除的路径特征：真实文件系统标记（home 前缀/常见根目录/技能目录字样）。
     * 刻意不放「桌面」等泛化词——「在桌面放一张海报」是生成请求，不该被排除。
     */
    private static final List<String> PATH_SIGNAL_KEYS = List.of(
            "~/", "/home/", "/usr/", "/etc/", "/opt/", "/var/", "/data/", "/works/",
            "skills/", "目录下", "目录里", "文件夹", "这个下面的");

    /** 文件操作动词：真实的目录/文件管理动作；不放「放到」这类交付语义词，避免误伤「生成后放到桌面」。 */
    private static final List<String> FILE_OP_VERB_KEYS = List.of(
            "替换", "复制", "拷贝", "移动", "迁移", "安装", "覆盖", "重命名", "删除",
            "cp ", "mv ", "rsync");

    /**
     * 路径特征 + 文件操作动词双命中 → 目录/文件管理任务，交回 chat（agent 有 shell/文件工具）。
     * 事故案例（2026-12-09）：「~/.workbuddy/skills/ppt-master 应该替换到 ~/.agents/skills 下面」——
     * 裸词 "ppt" 子串命中 "ppt-master"，规则直判 MEDIA_GENERATION，整句被当 PPT 主题
     * 生成无关演示文稿，真实文件操作完全没执行。
     */
    static boolean isFileOperationRequest(String msg) {
        return msg != null && containsAny(msg, PATH_SIGNAL_KEYS) && containsAny(msg, FILE_OP_VERB_KEYS);
    }

    /** 语音合成意图关键词（2026-12-12 起同 image：不再直判路由，只在分类器不可用时兜底）。 */
    private static final List<String> SPEECH_KEYS = List.of(
            "语音", "朗读", "tts", "转语音", "读出来", "念出来", "读一遍", "念一遍",
            "配音", "播报", "audio", "speech", "voice");

    /** PPT 生成意图关键词。 */
    private static final List<String> PPT_KEYS = List.of(
            "ppt", "演示文稿", "幻灯片", "做演示", "汇报材料", "slides", "deck", "powerpoint");

    /**
     * 否定词：媒体关键词<b>全部</b>处于否定语境时视为「拒绝生成」，不走媒体链路。
     * 事故（2026-12-11 会话 1796996188217-bzvjg8）：用户连发三句「不要生成ppt」
     * 「不要生成幻灯片」，系统连着生成了三份 PPT——containsAny 只看子串，把「不要生成」
     * 也当成了生成意图，用户越拒绝系统越起劲。单字「别」不放（「特别」「级别」会误伤）。
     */
    private static final List<String> MEDIA_NEGATION_KEYS = List.of(
            "不要", "不用", "不需要", "不必", "无需", "别做", "别生成", "别给我", "别搞", "别弄",
            "别整", "不是", "没让", "停止", "取消", "而非");

    /** 否定词回看窗口：关键词前多少字符内出现否定词即算被否定（「不要生成ppt」窗口=4）。 */
    private static final int NEGATION_LOOKBACK_CHARS = 10;

    /**
     * 超长文本不判媒体意图：粘贴这么长的内容几乎都是要分析/排查的素材（代码、日志、推理过程），
     * 不是「立刻生成图片」。事故（2026-12-11 同一会话）：32KB 的排查推理文本里带了
     * `PDF/Word/PPT` 这类文档工具描述字样，被规则直接判成 PPT 生成。
     * PPT 现已完全交由语义分类器判定（见 classifyIntent），本护栏只作用于 image/tts 规则快路。
     */
    static final int LONG_TEXT_MEDIA_GUARD_CHARS = 4000;

    /** 媒体关键词是否<b>全部</b>被否定（包内可见供单测）。任一命中处未被否定即不算——
     *  「不要画图，做个 ppt」里 ppt 未被否定（否定词在上一分句），仍应生成。 */
    static boolean isNegatedMediaRequest(String msg, List<String> keys) {
        if (msg == null || msg.isBlank()) {
            return false;
        }
        String lower = msg.toLowerCase(java.util.Locale.ROOT);
        boolean anyHit = false;
        for (String key : keys) {
            String kw = key.toLowerCase(java.util.Locale.ROOT);
            int at = lower.indexOf(kw);
            while (at >= 0) {
                anyHit = true;
                if (!negatedAt(lower, at)) {
                    return false;
                }
                at = lower.indexOf(kw, at + kw.length());
            }
        }
        return anyHit;
    }

    /** 关键词前一个分句里是否有否定词：否定必须与关键词同处一个短句才算数，
     *  否则「不要画图，做个 ppt」会被上一分句的「不要」误伤成拒绝。 */
    private static boolean negatedAt(String lower, int at) {
        int from = Math.max(0, at - NEGATION_LOOKBACK_CHARS);
        for (int i = at - 1; i >= from; i--) {
            if (isClauseSeparator(lower.charAt(i))) {
                from = i + 1;
                break;
            }
        }
        return from < at && containsRaw(lower.substring(from, at), MEDIA_NEGATION_KEYS);
    }

    /** 分句分隔符：否定作用域不跨越逗号、句号、分号、感叹号、问号与换行。 */
    private static boolean isClauseSeparator(char c) {
        return c == '，' || c == ',' || c == '。' || c == '.' || c == '；' || c == ';'
                || c == '！' || c == '!' || c == '？' || c == '?' || c == '\n';
    }

    /**
     * 剥掉代码内容后再判媒体关键词（包内可见供单测）：围栏代码块与行内代码里出现的
     * 「PPT/幻灯片/svg」是<b>讨论素材</b>而非生成指令——排查类消息常整段贴代码，
     * 里面一句 @Tool("…PDF/Word/PPT…") 就能把整轮路由带进媒体链路。
     * 未闭合围栏按「其后全是代码」处理（流式输入的中间态常见）。
     */
    static String stripCodeContent(String msg) {
        if (msg == null) {
            return "";
        }
        String s = msg.replaceAll("(?s)```.*?```", " ");
        s = s.replaceAll("(?s)```.*$", " ");
        s = s.replaceAll("`[^`\\n]{1,400}`", " ");
        return s;
    }

    /** 原文是否含任一关键词（子串口径，不做词边界——否定词表都是中文短语，不存在英文贴边问题）。 */
    private static boolean containsRaw(String text, List<String> keys) {
        for (String k : keys) {
            if (text.contains(k)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 券查询关键词：语义分类器判 coupon 后，用它把「查记录」与「领券」区分开——
     * 只影响遥测口径（两条路都进 chat + CouponTools，工具层话术自会区分）；
     * 2026-12-12 起「领券」字样不再直判领券场景，避免「领券活动有哪些」被强推领券流程。
     */
    private static final List<String> COUPON_QUERY_KEYS = List.of(
            "领券记录", "我领的券", "领了什么券", "美团券记录", "我的美团券", "领过哪些券");

    /** 聊天强信号：短句含这些词/符号时即使是图片会话也不粘滞（防止误路由）。 */
    private static final List<String> CHAT_SIGNAL_KEYS = List.of(
            "？", "?", "吗", "呢", "什么是", "为什么", "怎么", "如何",
            "调研", "研究", "查一下", "讲", "说", "聊", "介绍", "推荐", "解释", "翻译", "写");

    /** 图片粘滞窗口：距上次成功生图不超过此时长，短句延续生图意图。 */
    private static final long IMAGE_STICKY_MS = 5 * 60 * 1000L;

    /** 会话粘滞上下文：最近一次成功生图的 prompt 与时间（包内可见供单测）。 */
    record ImageSticky(String prompt, long at) {}

    private final ConcurrentHashMap<String, ImageSticky> imageSticky = new ConcurrentHashMap<>();

    /** 粘滞过期判定（包内可见供单测）：超 IMAGE_STICKY_MS 窗口即视为失效。 */
    static boolean isStickyExpired(ImageSticky s, long now) {
        return s == null || now - s.at() > IMAGE_STICKY_MS;
    }

    /**
     * 取「未过期」的生图粘滞上下文，过期即清。所有消费口（媒体分支、LLM 兜底分类器）
     * 统一走这里——2026-12-06 事故：classifyByLlm 直接 get() 不查过期，14 分钟前的
     * 过期 prompt（还是润色器反问句）被当新鲜上下文喂给分类器，「移动过去」被判成
     * 图内平移生图，答非所问。
     */
    private ImageSticky recentImageSticky(String sessionId) {
        ImageSticky s = sessionId == null ? null : imageSticky.get(sessionId);
        if (isStickyExpired(s, System.currentTimeMillis())) {
            if (s != null) {
                imageSticky.remove(sessionId);
            }
            return null;
        }
        return s;
    }

    /** LLM 分类出的完整生图描述（sessionId → 融合上下文的 prompt），handleMedia 消费后移除。 */
    private final ConcurrentHashMap<String, String> pendingImagePrompts = new ConcurrentHashMap<>();

    /**
     * LLM 分类出的媒体子类型（sessionId → kind），handleMedia 消费后移除。
     *
     * <p>语义判定与执行必须同源：分类器判成 ppt/tts，handleMedia 却再按关键词分流，
     * 就会出现「判了 ppt、消息里没 ppt 字样 → 掉进『请明确媒体类型』」的自相矛盾。
     * 超时未消费的条目不会泄漏——只有 MEDIA_GENERATION 意图才会走到 handleMedia，
     * 而该意图必然进 handleMedia；会话删除时一并清理。
     */
    private final ConcurrentHashMap<String, MediaKind> pendingMediaKinds = new ConcurrentHashMap<>();

    /** LLM 分类器判 ppt 时顺带产出的演示主题（sessionId → topic），handleMedia 消费后移除。 */
    private final ConcurrentHashMap<String, String> pendingPptTopics = new ConcurrentHashMap<>();

    /** 被叫停的无 hub 回合（媒体生成）：结果弃用标记，媒体分支开跑前/完成后消费；deleteSession 一并清理。 */
    private final ConcurrentHashMap<String, Boolean> stoppedTurns = new ConcurrentHashMap<>();

    /** 在途无 hub 回合的类型（media/sync）：叫停放锁只对 media 生效——sync 聊天写会话记忆，提前放锁有并发污染风险。 */
    private final ConcurrentHashMap<String, String> noHubTurnKinds = new ConcurrentHashMap<>();

    private volatile IntentClassifier cachedClassifier;
    private final LlmOutputParser llmOutputParser = new LlmOutputParser();
    private final IntentTelemetry intentTelemetry = new IntentTelemetry();
    /** 预算守卫单例（同步/流式研究链路共用），deleteSession 时清理。 */
    private volatile top.dddpeter.himate.tools.GuardedSearchTool searchBudgetGuard;

    /** 缓存失效判定（纯函数，双维度任一变更即重建；供单测直测）。 */
    static boolean classifierStale(IntentClassifier cached, String cachedPid, String cachedEffort,
                                   String curPid, String curEffort) {
        return cached == null || !Objects.equals(cachedPid, curPid) || !Objects.equals(cachedEffort, curEffort);
    }

    private IntentClassifier getClassifier() {
        // 分类器的两个可配维度：档案（profileId）与推理强度（effort）——任一变更即失效重建
        String curProfileId = tuningSettings.classifyProfileIdOrDefault();
        String curEffort = tuningSettings.classifyReasoningEffortOrEmpty();
        boolean stale = classifierStale(cachedClassifier, cachedClassifierProfileId, cachedClassifierEffort,
                curProfileId, curEffort);
        if (stale) {
            synchronized (this) {
                stale = classifierStale(cachedClassifier, cachedClassifierProfileId, cachedClassifierEffort,
                        curProfileId, curEffort);
                if (stale) {
                    // 意图分类默认走 default 档案（省 token 降延迟）；db 配置轻量档案
                    // （agent.classify.profile-id，设置页「意图分类模型」）则走轻量——
                    // 分类是无工具单轮小请求，主档案 60k prefill 拖慢每回合首 token（2026-12-10）
                    String profileId = curProfileId;
                    ModelProfile classifierProfile;
                    if (!profileId.isBlank()) {
                        var p = profileCatalog.findById(profileId);
                        classifierProfile = p != null ? p : aiConfig.defaultProfile();
                    } else {
                        classifierProfile = aiConfig.defaultProfile();
                    }
                    // 分类只需一个意图标签，不需要思考链：沿用同一档案但压低/关闭思考
                    // （agent.classify.reasoning-effort，设置页「分类器思考强度」）
                    dev.langchain4j.model.chat.ChatModel classifierModel = classifierProfile != null
                            ? modelFactory.chatModelOf(classifierProfile, curEffort.isBlank() ? null : curEffort)
                            : dev.langchain4j.model.openai.OpenAiChatModel.builder()
                                    .baseUrl("http://langchain4j.dev/demo/openai/v1")
                                    .apiKey("demo")
                                    .modelName("gpt-4o-mini")
                                    .timeout(java.time.Duration.ofSeconds(120))
                                    .build();
                    cachedClassifier = AiServices.builder(IntentClassifier.class)
                            .chatModel(classifierModel)
                            .build();
                    cachedClassifierProfileId = profileId;
                    cachedClassifierEffort = curEffort;
                }
            }
        }
        return cachedClassifier;
    }

    /** 缓存的分类器对应的档案 id（空=default）；配置变更时失效重建。 */
    private volatile String cachedClassifierProfileId = "";

    /** 缓存的分类器对应的推理强度（空=不设置）；配置变更时失效重建。 */
    private volatile String cachedClassifierEffort = "";

    /**
     * 请求是否携带文档附件（新 attachments 列表口径优先，旧单字段兜底）。
     * 2026-12-11 飞书多附件：文档问答的意图门槛与解析都必须认列表——
     * 只认旧 filePath 会让「一次发多份文档」丢掉除第一份外的全部文档。
     */
    static boolean hasDocumentAttachment(ChatRequest request) {
        return !docAttachments(request).isEmpty();
    }

    private Intent classifyIntent(ChatRequest request) {
        // 定时任务 AGENT 型投递直派简单聊天：cron 提示词（如「提醒喝水」「总结昨天」）不该被
        // 关键词表截胡到生图/研究链路——任务语义已经在建任务时由模型自己定过
        if (request.isForceSimpleChat()) {
            return Intent.SIMPLE_CHAT;
        }
        boolean hasLegacyFile = request.getFilePath() != null && !request.getFilePath().isBlank();
        if (hasLegacyFile || hasDocumentAttachment(request)) {
            intentTelemetry.recordIntent("file_qa");
            log.info("[trace] intent=file_qa reason=带文件路径 sessionId={}", request.getSessionId());
            return Intent.FILE_QA;
        }
        String msg = request.getMessage() == null ? "" : request.getMessage();
        // 2026-12-12：图片/语音/调研/领券的关键词直判全部取消（与 PPT 2026-12-11 改造同构）。
        // 旧实现「命中 IMAGE_KEYS 就生图」完全不看意图：用 matplotlib 绘制折线图、docker image、
        // 怎么换头像、海报设计技巧 都会直接烧一张图；「分析」一句话就把请求塞进联网调研链路。
        // 路由判定权统一交给语义分类器，这里只保留<b>否决类</b>规则——它们从不判生成，
        // 只把明显不是生成的请求拦回聊天：结构图（SVG/Mermaid 等代码绘制）与本地文件操作。
        if (isStructureDiagramRequest(msg)) {
            intentTelemetry.recordIntent("chat(结构图排除)");
            log.info("[trace] intent=chat reason=结构图排除 sessionId={}", request.getSessionId());
            return Intent.SIMPLE_CHAT;
        }
        // 文件操作排除：「把 ppt-master 替换到 xx/skills 下」含"ppt"字样但语义是目录替换——
        // 改走 chat，由有本地命令/文件工具的主 agent 承接真实文件操作
        if (isFileOperationRequest(msg)) {
            intentTelemetry.recordIntent("chat(文件操作排除)");
            log.info("[trace] intent=chat reason=文件操作排除 sessionId={}", request.getSessionId());
            return Intent.SIMPLE_CHAT;
        }
        // provider 配置排除：贴 Key/网关/模型名要求「用这个生成」= 要改媒体配置，而配置入口只有
        // 「设置 → 媒体」，对话链路改不了。走 chat 由模型如实说明，不能拿默认 provider 烧图充数
        if (isProviderConfigRequest(msg)) {
            intentTelemetry.recordIntent("chat(provider配置排除)");
            log.info("[trace] intent=chat reason=provider配置排除 sessionId={}", request.getSessionId());
            return Intent.SIMPLE_CHAT;
        }
        // 无明确否决：交给语义分类器理解自然语言（含图片/语音/PPT/调研/领券全部场景）
        return classifyByLlm(request, msg);
    }

    /**
     * 分类器不可用时的规则兜底（包内可见供单测）：语义判定是主路径，但分类器调用失败/输出
     * 解析失败时，不能让一句明确的「画一张猫」「做一份 AI 趋势的 ppt」落进聊天链路——主 agent
     * 没有生图/演示生成工具，用户会得到一段热情的文字而不是文件。
     *
     * <p>只在降级分支使用：正常路径绝不因关键词判生成（2026-12-12 起图片/语音也改为语义判定，
     * 关键词误命中不再有任何机会直接烧图/烧语音）。超长文本、结构图、文件操作与否定语境同样排除。
     */
    static MediaKind fallbackMediaKind(String msg) {
        String prose = stripCodeContent(msg);
        if (prose.isBlank() || prose.length() > LONG_TEXT_MEDIA_GUARD_CHARS) {
            return null;
        }
        if (isStructureDiagramRequest(prose) || isFileOperationRequest(prose)) {
            return null;
        }
        if (containsAny(prose, IMAGE_KEYS) && !isNegatedMediaRequest(prose, IMAGE_KEYS)) {
            return MediaKind.IMAGE;
        }
        if (containsAny(prose, SPEECH_KEYS) && !isNegatedMediaRequest(prose, SPEECH_KEYS)) {
            return MediaKind.TTS;
        }
        if (containsAny(prose, PPT_KEYS) && !isNegatedMediaRequest(prose, PPT_KEYS)) {
            return MediaKind.PPT;
        }
        return null;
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
            // 过期安全读取（原 get() 不查过期， stale 上下文是本事故主驱动之一）
            ImageSticky s = recentImageSticky(sessionId);
            String out = getClassifier().classify(buildClassifierContext(sessionId, s, msg)
                    + "\n【用户消息】" + msg);
            intentTelemetry.recordLlmLatency(System.currentTimeMillis() - start);
            JSONObject j = llmOutputParser.parseLlmJson(out);
            if (j == null) {
                log.warn("LLM 意图分类输出无法解析，降级短句粘滞: {}", out);
                intentTelemetry.recordParseFail();
                // 规则兜底先于粘滞：分类器挂了但用户明确要 PPT 时，别被上一张图的粘滞抢走
                MediaKind fb = fallbackMediaKind(msg);
                if (fb != null) {
                    pendingMediaKinds.put(sessionId, fb);
                    intentTelemetry.recordIntent(fb.name().toLowerCase(java.util.Locale.ROOT) + "(规则兜底)");
                    return Intent.MEDIA_GENERATION;
                }
                return stickToRecentImage(sessionId, msg)
                        ? Intent.MEDIA_GENERATION : Intent.SIMPLE_CHAT;
            }
            String intent = j.getString("intent");
            switch (intent == null ? "chat" : intent) {
                case "image" -> {
                    // 锚点守门（2026-12-15 修正）：无未过期生图上下文时，只拦「无明确生图动词」的
                    // 判定——「移动过去」这类对 chat 提议的确认句会被脑补成生图（2026-12-06 事故），
                    // 必须有锚；但首次明确生图请求（「帮我生成一张图」）天然无上下文，一刀切会把
                    // 明确意图也拦死（2026-12-13 柴犬法师图事故：分类器判对 image 却被降级 chat）。
                    // 有明确生图动词且非否定语境 → 放行，守门只管短句脑补。
                    if (imageIntentUnanchored(s) && !explicitImageIntent(msg)) {
                        log.info("[trace] intent=chat reason=image降级_无未过期生图上下文 sessionId={}", sessionId);
                        intentTelemetry.recordIntent("image降级chat(无生图上下文)");
                        return Intent.SIMPLE_CHAT;
                    }
                    // 防御式校验：imagePrompt 非空且长度钳制（防超长 prompt 打爆媒体 API）
                    String p = LlmOutputParser.validString(j, "imagePrompt", 500);
                    if (p != null) {
                        pendingImagePrompts.put(sessionId, p);
                    }
                    pendingMediaKinds.put(sessionId, MediaKind.IMAGE);
                    intentTelemetry.recordIntent("image");
                    return Intent.MEDIA_GENERATION;
                }
                case "tts" -> {
                    pendingMediaKinds.put(sessionId, MediaKind.TTS);
                    intentTelemetry.recordIntent("tts");
                    return Intent.MEDIA_GENERATION;
                }
                case "ppt" -> {
                    // 语义判 ppt 时顺带取主题：分类器已看过【最近对话】，提炼质量高于事后
                    // 单轮 extractPptTopic，也省一次调用；空则 handleMedia 走兜底提炼
                    String t = LlmOutputParser.validString(j, "pptTopic", 60);
                    if (t != null && !t.isBlank()) {
                        pendingPptTopics.put(sessionId, t);
                    }
                    pendingMediaKinds.put(sessionId, MediaKind.PPT);
                    intentTelemetry.recordIntent("ppt");
                    return Intent.MEDIA_GENERATION;
                }
                case "research" -> {
                    intentTelemetry.recordIntent("research");
                    return Intent.RESEARCH;
                }
                case "coupon" -> {
                    // 语义分类器只判「券场景」，领/查按关键词细分给遥测（两条链路都进 chat +
                    // CouponTools，工具层话术自会区分，误分只影响统计口径不影响行为）
                    boolean query = containsAny(stripCodeContent(msg), COUPON_QUERY_KEYS);
                    intentTelemetry.recordIntent(query ? "coupon_query" : "coupon_claim");
                    return query ? Intent.COUPON_QUERY : Intent.COUPON_CLAIM;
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
            // 同上：分类器不可用时先认明确关键词，避免「做份 PPT」退化成纯文字回答
            MediaKind fb = fallbackMediaKind(msg);
            if (fb != null) {
                pendingMediaKinds.put(sessionId, fb);
                intentTelemetry.recordIntent(fb.name().toLowerCase(java.util.Locale.ROOT) + "(规则兜底)");
                return Intent.MEDIA_GENERATION;
            }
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
        ImageSticky s = recentImageSticky(sessionId);
        return s != null;
    }

    /** LLM 判 image 的锚点守门（包内可见供单测）：无未过期生图上下文 → 降级 chat。 */
    static boolean imageIntentUnanchored(ImageSticky sticky) {
        return sticky == null;
    }

    /** 明确生图动词强命中（连续词形；「来一张」类可作代词延续的短语不在此列，见 MEASURE_WITH_CONTENT）。 */
    private static final List<String> EXPLICIT_IMAGE_VERBS = List.of(
            "画一", "画个", "画张", "画只", "画几", "画幅", "帮我画", "给我画", "画图", "文生图");

    /** 生成类动词后 16 字内出现图像名词——修饰语拆开的长句（事故原句形态）也能命中。 */
    private static final java.util.regex.Pattern VERB_THEN_IMAGE_NOUN = java.util.regex.Pattern
            .compile("(生成|做|出|整)[^，。！？!?\n]{0,16}(图|图片|插画|海报|头像|壁纸)");

    /** 「来/出/整 + 量词张/幅 + ≥3 字实体内容」：口语明确请求；「再来一张」量词后无内容不命中。 */
    private static final java.util.regex.Pattern MEASURE_WITH_CONTENT = java.util.regex.Pattern
            .compile("(来|出|整)(一)?[张幅][^\\s，。！？、!?\n]{3,}");

    /**
     * 消息是否带<b>明确</b>生图意图（包内可见供单测）。锚点守门的放行口——首次明确生图请求
     * 天然无粘滞上下文，凭消息本身的动词形态直通（2026-12-13 柴犬法师图事故：分类器判对
     * image 却被「无上下文」一刀切降级 chat）。IMAGE_KEYS 词表两向不可用：「来一张/一张图」
     * 会放「再来一张」这类代词延续（正是要拦的脑补形态），而「生成…图片」被修饰语拆开后
     * 一个都命中不了——改认动词形态。护栏同 fallbackMediaKind：否定语境（「不用生成
     * 图片了」）、超长文本（2026-12-11 分析素材口径）、结构图/文件操作（虽然
     * classifyIntent 否决规则先行排除，此处防御式复读）都不算明确意图。
     */
    static boolean explicitImageIntent(String msg) {
        if (msg == null || msg.isBlank()) {
            return false;
        }
        String prose = stripCodeContent(msg);
        if (prose.isBlank() || prose.length() > LONG_TEXT_MEDIA_GUARD_CHARS) {
            return false;
        }
        if (isStructureDiagramRequest(prose) || isFileOperationRequest(prose)) {
            return false;
        }
        if (isNegatedMediaRequest(prose, IMAGE_KEYS)) {
            return false;
        }
        return containsAny(prose, EXPLICIT_IMAGE_VERBS)
                || VERB_THEN_IMAGE_NOUN.matcher(prose).find()
                || MEASURE_WITH_CONTENT.matcher(prose).find();
    }

    /**
     * 分类器上下文组装：粘滞生图 prompt + 最近对话块。此前只给「最近生成的图片描述」，
     * 分类器看不到主对话——agent 刚提议完「挪文件说一声就办」，「移动过去」这句确认
     * 被拿着过期生图 prompt 脑补成图内平移（2026-12-06 事故）。
     */
    private String buildClassifierContext(String sessionId, ImageSticky sticky, String currentMessage) {
        StringBuilder sb = new StringBuilder();
        if (sticky != null) {
            sb.append("【最近生成的图片描述】").append(sticky.prompt()).append('\n');
        }
        try {
            String conv = recentConversationBlock(sessionMessageStore.load(sessionId),
                    currentMessage, 4, 300, 1200);
            if (!conv.isEmpty()) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(conv);
            }
        } catch (Exception e) {
            log.debug("读取最近对话构建分类器上下文失败，降级: {}", e.getMessage());
        }
        return sb.length() == 0 ? "（无可用上下文）" : sb.toString();
    }

    /**
     * 最近对话块（包内可见供单测）：从会话消息副本取最近 maxMessages 条 user/assistant
     * 文本消息，按时间序拼成【最近对话】块；逐条截 maxPerMessage、总长钳 maxTotal（超预算
     * 丢最旧）——分类器是无记忆的轻量单轮调用，不能被长历史打爆。尾部与当前消息重复的
     * 条目剔除（classify 时该消息可能已被前端防抖推送入库）。
     */
    static String recentConversationBlock(List<Object> messages, String currentMessage,
                                          int maxMessages, int maxPerMessage, int maxTotal) {
        if (messages == null || messages.isEmpty() || maxMessages <= 0) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        for (int i = messages.size() - 1; i >= 0 && lines.size() < maxMessages; i--) {
            if (!(messages.get(i) instanceof Map<?, ?> map)) {
                continue;
            }
            if (!(map.get("content") instanceof String text) || text.isBlank()) {
                continue;
            }
            String speaker = switch (String.valueOf(map.get("role"))) {
                case "user" -> "用户";
                case "assistant" -> "助手";
                default -> null;
            };
            if (speaker == null) {
                continue;
            }
            if (i == messages.size() - 1 && "用户".equals(speaker) && text.equals(currentMessage)) {
                continue;
            }
            if (text.length() > maxPerMessage) {
                text = text.substring(0, maxPerMessage) + "…";
            }
            lines.add(speaker + "：" + text.replace('\n', ' '));
        }
        java.util.Collections.reverse(lines);
        while (String.join("\n", lines).length() > maxTotal && lines.size() > 1) {
            lines.remove(0);
        }
        if (lines.isEmpty()) {
            return "";
        }
        return "【最近对话】\n" + String.join("\n", lines);
    }

    // ======================== 工具方法 ========================

    public static String ensureSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return UUID.randomUUID().toString();
        }
        // sessionId 会成为记忆文件名/目录键直通落盘：白名单校验挡住路径分隔符、
        // 大小写碰撞（Windows 文件系统大小写不敏感，"A" 与 "a" 同文件）与含空格的串话面
        if (!top.dddpeter.himate.db.SessionMetaStore.SAFE_ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("非法 sessionId（只允许字母数字._-，≤120 字符）");
        }
        return sessionId;
    }

    /** 删除会话：级联清理定时任务 + 清内存缓存 + 删持久化文件 + 清理预算计数。会话生成中拒绝（防删后消息副本"复活"与半截回合）。 */
    public void deleteSession(String sessionId) {
        java.util.concurrent.atomic.AtomicBoolean lock = sessionLocks.get(sessionId);
        if ((lock != null && lock.get()) || streamHubs.containsKey(sessionId)) {
            throw new IllegalStateException("会话正在生成中，等当前回复完成后再删除");
        }
        cronManager.cancelBySession(sessionId);
        registry.clearSession(sessionId);
        sessionMessageStore.delete(sessionId);
        sessionMetaStore.deleteSession(sessionId);
        todoStore.deleteBySession(sessionId);
        turnStore.deleteBySession(sessionId);
        topicDrift.forgetSession(sessionId);
        if (a2aTaskStore != null) {
            a2aTaskStore.deleteBySession(sessionId);
        }
        imageSticky.remove(sessionId);
        pendingImagePrompts.remove(sessionId);
        pendingMediaKinds.remove(sessionId);
        pendingPptTopics.remove(sessionId);
        stoppedTurns.remove(sessionId);
        stopSignals.clear(sessionId);
        noHubTurnKinds.remove(sessionId);
        runtimeStreams.remove(sessionId);
        sessionPresence.remove(sessionId);
        log.info("会话已删除: {}", sessionId);
    }

    /**
     * 手动触发会话记忆压缩（绕过自动压缩的阈值与冷却）。
     * 硬约束：会话生成中不能压缩——与删除会话同款检查，防止压缩与生成线程争抢同一记忆窗口。
     */
    public Map<String, Object> compactSession(String sessionId) {
        ensureSession(sessionId);
        boolean exists = sessionMetaStore.listSessions().stream()
                .anyMatch(s -> sessionId.equals(String.valueOf(s.get("id"))));
        if (!exists) {
            throw new IllegalArgumentException("会话不存在: " + sessionId);
        }
        java.util.concurrent.atomic.AtomicBoolean lock = sessionLocks.get(sessionId);
        if ((lock != null && lock.get()) || streamHubs.containsKey(sessionId)) {
            return Map.of("ok", false, "outcome", "busy", "error", "会话正在生成中，等当前回复完成后再压缩");
        }
        top.dddpeter.himate.memory.AutoCompactingChatMemory.CompactOutcome outcome =
                registry.compactSessionMemory(sessionId);
        log.info("手动压缩会话记忆: id={} outcome={}", sessionId, outcome);
        return switch (outcome) {
            case COMPACTED -> Map.of("ok", true, "outcome", "compacted");
            case NOTHING_TO_COMPACT -> Map.of("ok", false, "outcome", "nothing_to_compact",
                    "error", "没有可压缩的内容（窗口太薄或摘要已是最新的）");
            case BUSY -> Map.of("ok", false, "outcome", "busy", "error", "已有压缩在进行，请稍候");
            case FAILED -> Map.of("ok", false, "outcome", "failed", "error", "压缩失败，详情见服务端日志");
        };
    }

    private static boolean containsAny(String text, String... keywords) {
        String lower = text.toLowerCase();
        for (String kw : keywords) {
            if (containsKeyword(lower, kw.toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAny(String text, List<String> keywords) {
        return containsAny(text, keywords.toArray(new String[0]));
    }

    /**
     * 关键词命中：中文词按子串包含；纯 ASCII 字母词要求两侧都不是 ASCII 字母（词边界）——
     * 否则 "review" 会命中 "preview"、"voice" 会命中 "invoice"，普通提问被误路由进
     * 调研/媒体链路（吃错误的温度档与预算）。混合书写（"review一下"）不受影响：汉字不是
     * ASCII 字母，边界判定放行。
     */
    static boolean containsKeyword(String lowerText, String lowerKeyword) {
        int at = lowerText.indexOf(lowerKeyword);
        if (at < 0) {
            return false;
        }
        if (!isAsciiLettersOnly(lowerKeyword)) {
            return true;
        }
        do {
            char before = at == 0 ? ' ' : lowerText.charAt(at - 1);
            int end = at + lowerKeyword.length();
            char after = end >= lowerText.length() ? ' ' : lowerText.charAt(end);
            if (!isAsciiLetter(before) && !isAsciiLetter(after)
                    && !isTechConnector(before) && !isTechConnector(after)) {
                return true;
            }
            at = lowerText.indexOf(lowerKeyword, at + 1);
        } while (at >= 0);
        return false;
    }

    private static boolean isAsciiLettersOnly(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (!isAsciiLetter(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    /**
     * 英文词的非字母技术标记（连字符/数字/下划线/点号）：贴边不算词边界——
     * "ppt-master" 里的 "ppt" 与 "master" 是同一个技术词的两半，不应拆开误命中
     * （2026-12-09 事故：裸词 "ppt" 子串命中目录名 "ppt-master"，目录替换请求被
     * 误路由进 PPT 生成）。中文贴边不受影响：汉字不是本表字符，边界判定放行。
     */
    private static boolean isTechConnector(char c) {
        return c == '-' || c == '_' || c == '.' || Character.isDigit(c);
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
