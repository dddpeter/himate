package top.dddpeter.himate.service;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import top.dddpeter.himate.config.AgentTuningSettings;
import top.dddpeter.himate.config.McpFirstToolProvider;
import top.dddpeter.himate.config.McpManager;
import top.dddpeter.himate.llm.HallucinatedToolRecovery;
import top.dddpeter.himate.llm.ToolArgumentsRecoveryHandler;
import top.dddpeter.himate.llm.UserStopPropagatingErrorHandler;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.web.search.WebSearchTool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.config.AiConfig;
import top.dddpeter.himate.config.ModelFactory;
import top.dddpeter.himate.coupon.CouponTools;
import top.dddpeter.himate.memory.AutoCompactingChatMemory;
import top.dddpeter.himate.memory.FileChatMemoryStore;
import top.dddpeter.himate.memory.MemoryTools;
import top.dddpeter.himate.model.ModelProfile;
import top.dddpeter.himate.skills.SkillRegistry;
import top.dddpeter.himate.skills.SkillTools;
import top.dddpeter.himate.tools.GuardedSearchTool;
import top.dddpeter.himate.tools.DocumentTools;
import top.dddpeter.himate.tools.FileTools;
import top.dddpeter.himate.tools.GitTools;
import top.dddpeter.himate.tools.ImageTools;
import top.dddpeter.himate.tools.TodoTools;
import top.dddpeter.himate.tools.ShellTools;
import top.dddpeter.himate.web.WebFetchTools;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * AiService 实例注册表：按「模型档案 × 链路 × 同步/流式」构建并缓存 assistant。
 *
 * <p>profileId="default" 时使用启动期 Bean（行为与档案化之前逐字节一致）；
 * 其余档案经 {@link ModelFactory} 动态构建。档案增删改时按 profileId 前缀失效，
 * 下次请求懒重建。会话记忆窗口（20 条，落盘）由本组件统一持有。
 */
@Component
public class AssistantRegistry {

    private static final Logger log = LoggerFactory.getLogger(AssistantRegistry.class);

    public static final String DEFAULT_PROFILE_ID = "default";

    /**
     * MCP 同名冲突时反向豁免的内置保护名单：内置搜索（webSearch）带会话级搜索预算守卫与
     * 无引擎降级指引（2026-12-10 定案「MCP 工具优先于内置的，但是搜索工具除外」），
     * 同名 MCP 工具会被剔除；名单外维持 MCP 优先。内置搜索完全未配置时清单中本就没有
     * webSearch，MCP 同名工具自然顶上，无需额外分支。
     */
    static final Set<String> MCP_MERGE_PROTECTED_BUILTIN_TOOLS = Set.of("webSearch");

    /**
     * 外层工具超时预算解析器：按工具名实时求外层预算（毫秒）。
     *
     * <p>核心不变量：<b>外层预算 ≥ 内层预算</b>。外层（{@code ToolTimeoutExecutor}）比内层短时，
     * 会先把调用掐断——内层自带的长预算形同虚设，被强杀的前台进程还会继续跑成孤儿
     * （2026-12-26 实机事故：全量测试监视被掐断、Maven 仍在后台跑）。
     *
     * <p>shell 家族的上限是运行时可配的（{@code ShellSettings}，设置页改完下一轮即生效），
     * 故必须动态求值，不能在 provider 构造时算死。
     */
    private java.util.function.Function<String, Long> toolTimeoutResolver() {
        return toolName -> {
            if (!AgentTuningSettings.SHELL_FAMILY_TOOLS.contains(toolName)) {
                return null;
            }
            // 外层 = 内层上限 + 60s 余量（内层自己掐断才是权威，外层只兜底防挂死）
            long inner = shellTools.effectiveMaxTimeoutSeconds() * 1000L;
            return inner + 60_000L;
        };
    }

    /** 构造带动态超时解析器的 provider（四处链路共用同一装配口径）。 */
    private McpFirstToolProvider toolProvider(List<Object> tools) {
        return new McpFirstToolProvider(mcpManager, tools,
                MCP_MERGE_PROTECTED_BUILTIN_TOOLS, usageStatsStore, lessonRecorder, hookService,
                tuningSettings.toolTimeoutMsOrDefault(),
                tuningSettings.mergedToolTimeoutOverrides(),
                toolTimeoutResolver());
    }

    private static final int MAX_CACHE_SIZE = 32;
    private static final long MEMORY_TTL_MINUTES = 30;

    /**
     * 同轮多工具并发执行池（仅主链路 CHAT）。模型在一轮里发出多个互相独立的工具调用
     * （典型场景：同轮派发两个 Task 子代理）时并发跑，串行时总耗时是各工具之和。
     *
     * <p>不用 langchain4j 默认池（虚拟线程或 {@code ThreadPoolExecutor(0, MAX_VALUE, ..., SynchronousQueue)}，
     * 每工具一线程且不复用）；这里给有界 daemon 池，队列满走 CallerRunsPolicy 退回调用线程
     * 串行执行——不抛拒绝异常、不炸整个回合。子代理链（worker/scout）不启用并发：
     * 它们本身就是被并发调度的对象，且 {@code WorkerAutoApprove} 依赖同线程 ThreadLocal。
     */
    private static final java.util.concurrent.ExecutorService TOOL_CONCURRENCY_POOL = newToolPool();

    private static java.util.concurrent.ExecutorService newToolPool() {
        java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.ThreadFactory factory = r -> {
            Thread t = new Thread(r, "tool-concurrent-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        return new java.util.concurrent.ThreadPoolExecutor(8, 8, 60L, TimeUnit.SECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(64), factory,
                new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
    }

    /** assistant 链路家族。 */
    public enum Family { CHAT, RESEARCH, DOCQA }

    /** 请求转换器别名：压缩过长的 BiFunction 泛型签名（baseTransformers/researchTransformers/roundCounting 共用）。 */
    @FunctionalInterface
    private interface ChatRequestTransformer extends
            java.util.function.BiFunction<dev.langchain4j.model.chat.request.ChatRequest, Object,
                    dev.langchain4j.model.chat.request.ChatRequest> {
    }

    /** 当前请求会话 ID 的线程绑定（供工具层读取，如搜索预算守卫的同步兜底）。 */
    public static final ThreadLocal<String> CURRENT_SESSION_ID = new ThreadLocal<>();

    /**
     * 用户指定技能的会话键表（chat/chatStream 已绑定）。不用 ThreadLocal：流式 agent 循环
     * 第 2+ 轮的请求构建跑在 HTTP 客户端回调线程上，ThreadLocal 在那里不可见——技能全文
     * 只注入了第 1 轮出站请求的 system message 且不进 ChatMemory，旧实现下多轮任务从
     * 第 2 轮起技能指令静默丢失（与 reasoning_effort 丢失同类问题，会话键表是唯一可靠通道）。
     */
    private final ConcurrentHashMap<String, java.util.List<String>> forcedSkillsBySession =
            new ConcurrentHashMap<>();

    /** 绑定某会话的用户指定技能（空清单=清除）。chat/chatStream 入口调用。 */
    public void bindForcedSkills(String sessionId, java.util.List<String> skills) {
        if (sessionId == null) {
            return;
        }
        if (skills == null || skills.isEmpty()) {
            forcedSkillsBySession.remove(sessionId);
        } else {
            forcedSkillsBySession.put(sessionId, skills);
        }
    }

    /** 解绑某会话的用户指定技能（流收尾/同步结束调用；任意线程可调）。 */
    public void unbindForcedSkills(String sessionId) {
        if (sessionId != null) {
            forcedSkillsBySession.remove(sessionId);
        }
    }

    private final ModelFactory modelFactory;
    private final AiConfig aiConfig;
    private final ModelProfileCatalog profileCatalog;
    private final McpManager mcpManager;
    private final top.dddpeter.himate.db.LlmUsageStatsStore usageStatsStore;

    /** 教训观察记录器（PLAN-LESSON-PIPELINE 阶段 1）：工具装饰链观察层 + 入口纠正钩子。 */
    private final top.dddpeter.himate.config.LessonObservationRecorder lessonRecorder;
    private final WebSearchTool webSearchTool;
    private final MemoryTools memoryTools;
    private final SkillRegistry skillRegistry;
    private final SkillTools skillTools;
    private final ShellTools shellTools;
    private final FileTools fileTools;
    private final GitTools gitTools;
    private final DocumentTools documentTools;
    private final TodoTools todoTools;
    private final WebFetchTools webFetchTools;
    private final ImageTools imageTools;
    private final CouponTools couponTools;
    /** A2A 出站工具（PLAN-A2A-V1 #15）：可选字段注入——构造器已 30 参，加参会破坏全部测试构造点。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.a2a.A2aTools a2aTools;
    /** 条件注册判定（有启用的出站对端才挂工具，省 token）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.a2a.A2aClient a2aClient;
    /**
     * Scout 委派工具（PLAN-SUBAGENT-MVP）：字段注入——AssistantRegistry→ScoutTools→ScoutService
     * 构成环，ScoutService 侧的 AssistantRegistry 参数以 {@code @Lazy} 打断（构造器已 30 参，
     * 加参会破坏全部测试构造点，故不动）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.agent.scout.ScoutTools scoutTools;
    /**
     * 回合级工作阶段与计划出口工具（PLAN-AUTO-PLAN-EXECUTE）：字段注入——构造器已 30 参，
     * 加参会破坏全部测试构造点；缺失（测试环境）时阶段注入与工具注册整体跳过。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.chat.WorkStageService workStageService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.chat.PlanSubmitTools planSubmitTools;
    private final top.dddpeter.himate.cron.CronTools cronTools;
    private final top.dddpeter.himate.memory.UserMemoryTools userMemoryTools;
    private final top.dddpeter.himate.memory.UserMemoryStore userMemoryStore;
    private final top.dddpeter.himate.project.ProjectDocsReader projectDocs;
    private final FileChatMemoryStore fileChatMemoryStore;
    private final top.dddpeter.himate.memory.MemoryCheckpointStore memoryCheckpointStore;
    private final top.dddpeter.himate.memory.HistoryRecallTools historyRecallTools;
    private final AgentRoundTracker roundTracker;
    private final AgentTuningSettings tuningSettings;
    private final top.dddpeter.himate.db.AgentTurnStore turnStore;
    private final top.dddpeter.himate.chat.ChatModeService chatModeService;
    /** 在途 LLM 流取消表（真停止·物理掐断）：roundCounting 每轮武装会话归属。 */
    private final top.dddpeter.himate.llm.LlmStreamCancellation llmCancellation;

    /** scout 记忆（独立于主会话）：只读侦察子智能体用，记忆 id 前缀 scout-，落盘目录天然隔离。 */
    private final ConcurrentHashMap<String, AutoCompactingChatMemory> scoutMemoryStore = new ConcurrentHashMap<>();
    /** scout 记忆最近访问时刻（TTL 清理用）。 */
    private final ConcurrentHashMap<String, Long> scoutMemoryLastAccess = new ConcurrentHashMap<>();

    /** assistant 缓存：key = profileId|family|mode。 */
    private final ConcurrentHashMap<String, Object> cache = new ConcurrentHashMap<>();

    /** 每会话聊天记忆窗口（自动压缩，落盘）。 */
    private final ConcurrentHashMap<String, AutoCompactingChatMemory> memoryStore = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> memoryLastAccess = new ConcurrentHashMap<>();
    /** 会话最近一次所用模型档案 id（chatMemoryProvider 捕获；压缩阈值按它解析窗口，null=未见过/默认）。 */
    private final ConcurrentHashMap<String, String> profileIdBySession = new ConcurrentHashMap<>();
    /** 每会话的压缩进度监听：流式链路挂 SSE hub，流结束摘除；无条目=无人在听。 */
    private final ConcurrentHashMap<String, AutoCompactingChatMemory.CompactionListener> compactionListeners =
            new ConcurrentHashMap<>();
    /**
     * 每会话的进行中任务供给器（压缩摘要注入用）：会话键表 + {@link #memoryFor} 创建记忆时回填。
     * 不能只挂到记忆对象上——langchain4j 流式链路的记忆在 {@code TokenStream.start()} 内才创建，
     * 首回合挂供给器时 memoryStore 还没有条目（曾致首轮大消息压缩时缺「当前任务」注入）。
     */
    private final ConcurrentHashMap<String, java.util.function.Supplier<String>> currentTaskSuppliers =
            new ConcurrentHashMap<>();
    /**
     * 每会话记忆的停止信号探针（叫停时压缩让路）：会话键表 + {@link #memoryFor} 创建记忆时
     * 回填，同 {@link #currentTaskSuppliers} 的键表模式——首回合记忆在压缩时才创建，
     * 挂探针时 memoryStore 可能还没有条目（探针缺失＝压缩不让路＝锁卡死事故复拑口）。
     */
    private final ConcurrentHashMap<String, java.util.function.BooleanSupplier> memoryStopChecks =
            new ConcurrentHashMap<>();
    private final ScheduledExecutorService cleanupScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "memory-cleanup");
        t.setDaemon(true);
        return t;
    });
    /** 触发压缩的估算 token 阈值（application.yml 可覆盖）。 */
    private final double compactThresholdTokens;

    /** per-model 压缩覆盖 db 键（app_config JSON：{档案id: {threshold/ceiling/keepRecent/foldGate}}）。 */
    static final String COMPACTION_OVERRIDES_DB_KEY = "agent.memory.compaction-overrides";

    /** 搜索预算守卫单例（同步/流式研究链路共用）。 */
    private volatile GuardedSearchTool searchBudgetGuard;

    /** 键值配置存取（折叠摘要模型 db 优先读取）。 */
    private final top.dddpeter.himate.db.SessionMetaStore sessionMetaStore;

/** hook 编排（PLAN-HOOKS）：给工具包装链最外层套用户策略闸；可为 null（测试）。 */
private final top.dddpeter.himate.hooks.HookService hookService;

/** hook 改写登记表（PLAN-HOOKS-REWRITE）：模型历史读取时按登记替换工具入参；可为 null。 */
private final top.dddpeter.himate.hooks.HookRewriteRegistry hookRewrites;

    public AssistantRegistry(ModelFactory modelFactory,
                             top.dddpeter.himate.llm.LlmStreamCancellation llmCancellation,
                             AiConfig aiConfig,
                             ModelProfileCatalog profileCatalog,
                             McpManager mcpManager,
                             top.dddpeter.himate.db.LlmUsageStatsStore usageStatsStore,
                             top.dddpeter.himate.config.LessonObservationRecorder lessonRecorder,
                             ObjectProvider<WebSearchTool> webSearchToolProvider,
                             ObjectProvider<MemoryTools> memoryToolsProvider,
                             top.dddpeter.himate.memory.UserMemoryStore userMemoryStore,
                             top.dddpeter.himate.memory.UserMemoryTools userMemoryTools,
                             top.dddpeter.himate.project.ProjectDocsReader projectDocs,
                             SkillRegistry skillRegistry,
                             SkillTools skillTools,
                             ShellTools shellTools,
                             FileTools fileTools,
                             GitTools gitTools,
                             DocumentTools documentTools,
                             TodoTools todoTools,
                             WebFetchTools webFetchTools,
                             ImageTools imageTools,
                             CouponTools couponTools,
                             top.dddpeter.himate.cron.CronTools cronTools,
                             FileChatMemoryStore fileChatMemoryStore,
                             top.dddpeter.himate.memory.MemoryCheckpointStore memoryCheckpointStore,
                             top.dddpeter.himate.memory.HistoryRecallTools historyRecallTools,
                             AgentRoundTracker roundTracker,
                             AgentTuningSettings tuningSettings,
                             top.dddpeter.himate.db.AgentTurnStore turnStore,
                             top.dddpeter.himate.chat.ChatModeService chatModeService,
                             top.dddpeter.himate.db.SessionMetaStore sessionMetaStore,
                             top.dddpeter.himate.hooks.HookService hookService,
                             org.springframework.core.env.Environment env,
                             top.dddpeter.himate.hooks.HookRewriteRegistry hookRewrites) {
        this.modelFactory = modelFactory;
        this.llmCancellation = llmCancellation;
        this.aiConfig = aiConfig;
        this.profileCatalog = profileCatalog;
        this.mcpManager = mcpManager;
        this.usageStatsStore = usageStatsStore;
        this.lessonRecorder = lessonRecorder;
        this.hookService = hookService;
        this.hookRewrites = hookRewrites;
        this.webSearchTool = webSearchToolProvider.getIfAvailable();
        this.memoryTools = memoryToolsProvider.getIfAvailable();
        this.userMemoryStore = userMemoryStore;
        this.userMemoryTools = userMemoryTools;
        this.projectDocs = projectDocs;
        this.skillRegistry = skillRegistry;
        this.skillTools = skillTools;
        this.shellTools = shellTools;
        this.fileTools = fileTools;
        this.gitTools = gitTools;
        this.documentTools = documentTools;
        this.todoTools = todoTools;
        this.webFetchTools = webFetchTools;
        this.imageTools = imageTools;
        this.couponTools = couponTools;
        this.cronTools = cronTools;
        this.fileChatMemoryStore = fileChatMemoryStore;
        this.memoryCheckpointStore = memoryCheckpointStore;
        this.historyRecallTools = historyRecallTools;
        this.roundTracker = roundTracker;
        this.tuningSettings = tuningSettings;
        this.turnStore = turnStore;
        this.chatModeService = chatModeService;
        this.sessionMetaStore = sessionMetaStore;
        this.compactThresholdTokens = env.getProperty("agent.memory.compact-threshold-tokens", Double.class, 24_000d);
        log.info("AssistantRegistry 初始化: webSearch={} memoryTools={} skills={} compactThreshold={}tok",
                webSearchTool != null ? "on" : "off",
                memoryTools != null ? "on" : "off",
                skillRegistry.active().size(),
                (int) compactThresholdTokens);
        cleanupScheduler.scheduleAtFixedRate(this::cleanupExpiredMemory, 10, 10, TimeUnit.MINUTES);
    }

    // ==================== 对外 API ====================

    /** 获取同步 assistant（懒构建缓存）。 */
    public HiMateAssistant syncAssistant(String profileId, ModelProfile profile, Family family) {
        guardCapacity();
        String key = cacheKey(profileId, family, "sync");
        return (HiMateAssistant) cache.computeIfAbsent(key, k -> buildSync(profileId, profile, family));
    }

    /**
     * 获取同步 assistant，默认档案按 id 从 DB 解析（service 传 default 时省一次解析）。
     * profile 为 null 且 profileId 非 default 时视为档案已删，回退默认。
     */
    public HiMateAssistant syncAssistantFor(String profileId, Family family) {
        if (!DEFAULT_PROFILE_ID.equals(profileId)) {
            return syncAssistant(profileId, profileCatalog.findById(profileId), family);
        }
        return syncAssistant(profileId, null, family);
    }

    /** 获取流式 assistant（懒构建缓存）。 */
    public StreamingAssistant streamAssistant(String profileId, ModelProfile profile, Family family) {
        guardCapacity();
        String key = cacheKey(profileId, family, "stream");
        return (StreamingAssistant) cache.computeIfAbsent(key, k -> buildStream(profileId, profile, family));
    }

    /** 流式版 {@link #syncAssistantFor}。 */
    public StreamingAssistant streamAssistantFor(String profileId, Family family) {
        if (!DEFAULT_PROFILE_ID.equals(profileId)) {
            return streamAssistant(profileId, profileCatalog.findById(profileId), family);
        }
        return streamAssistant(profileId, null, family);
    }

    /** 默认档案变更（env 迁移/用户改默认档案）后全量失效。 */
    public void invalidateDefault() {
        invalidateProfile(DEFAULT_PROFILE_ID);
    }

    /** 容量保护：缓存条目超限时整体清空，下轮请求懒重建（构建成本低，避免无限增长）。 */
    private void guardCapacity() {
        if (cache.size() >= MAX_CACHE_SIZE) {
            log.warn("assistant 缓存达到上限 {}，整体清空待重建", MAX_CACHE_SIZE);
            cache.clear();
        }
    }

    /** 档案变更后按 profileId 失效（前缀匹配，下一请求懒重建）。 */
    public void invalidateProfile(String profileId) {
        cache.keySet().removeIf(k -> k.startsWith(profileId + "|"));
        log.info("已失效档案 assistant 缓存: profileId={}", profileId);
    }

    /** 全量失效（档案列表整体变更时）。 */
    public void invalidateAllProfiles() {
        cache.clear();
        log.info("已全量失效 assistant 缓存");
    }

    /** 删会话：清内存记忆窗口 + 删落盘文件 + 删压缩检查点 + 清搜索预算 + 清会话档案绑定。 */
    public void clearSession(String sessionId) {
        memoryStore.remove(sessionId);
        memoryLastAccess.remove(sessionId);
        memoryStopChecks.remove(sessionId);
        // TTL 清理（cleanupExpiredMemory）以 memoryLastAccess 为遍历源，
        // lastAccess 已删则档案绑定永远轮不到清理 —— 必须在此同步摘除
        profileIdBySession.remove(sessionId);
        compactionListeners.remove(sessionId);
        currentTaskSuppliers.remove(sessionId);
        forcedSkillsBySession.remove(sessionId);
        fileChatMemoryStore.deleteMessages(sessionId);
        memoryCheckpointStore.deleteSession(sessionId);
        fileTools.clearSession(sessionId);
        if (searchBudgetGuard != null) {
            searchBudgetGuard.clearSession(sessionId);
        }
        webFetchTools.clearSession(sessionId);
        log.info("会话服务端状态已清除: {}", sessionId);
    }

    /**
     * 修复某会话记忆中的畸形消息序列（LLM 调用失败后调用，防脏序列在后续每轮复发）。
     * 会话无活动记忆或序列本就干净时为空操作。
     *
     * @return 是否发生了修复
     */
    public boolean sanitizeSessionMemory(String sessionId) {
        AutoCompactingChatMemory memory = memoryStore.get(sessionId);
        return memory != null && memory.sanitize();
    }

    /**
     * 手动触发某会话记忆压缩（前端「立即压缩记忆」按钮）。会话尚无记忆窗口时按需创建
     * （空窗口返回「无可压缩」）。生成中的拒绝在上游服务层做（与删除会话同款检查）。
     */
    public AutoCompactingChatMemory.CompactOutcome compactSessionMemory(String sessionId) {
        return memoryFor(sessionId, profileIdBySession.get(sessionId)).compactNow();
    }

    /**
     * 把一对「用户请求 + 助手结论」直接写进会话记忆（媒体回合专用）。
     *
     * <p>媒体链路（图片/语音/PPT）不过 LLM、不生成 UserMessage/AiMessage，若不显式补写，
     * 模型下一轮完全看不到「刚才生成过图」——2026-12-25 实测：用户贴自定义凭证要求用该模型
     * 生图，系统生成后又问「为什么没用我的配置」，模型答「我这轮没生成任何图片」，因为它手上
     * 确实没有这条记录，只能去翻折叠摘要里的旧事，表现成上下文断裂。
     *
     * @param userText      用户本轮的原始请求（落记忆前做长度钳制，防超长 prompt 撑窗口）
     * @param assistantText 对外播报的结论文案（「已为你生成图片」+ 产物链接）
     * @return 写入的消息条数（会话窗口异常时返回 0）
     */
    public int appendTurnToMemory(String sessionId, String userText, String assistantText) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        // 先脱敏再截断：用户常把 API Key/网关地址直接贴进对话（2026-12-25 事故原句就带明文
        // sk-… Key）——记忆窗口每轮都会重放进上游请求，密钥落进去等于持续外发
        String user = clampMemoryText(redactSecrets(userText), MEDIA_MEMORY_USER_CHARS);
        String ai = clampMemoryText(redactSecrets(assistantText), MEDIA_MEMORY_AI_CHARS);
        if (user.isEmpty() && ai.isEmpty()) {
            return 0;
        }
        try {
            AutoCompactingChatMemory memory = memoryFor(sessionId, profileIdBySession.get(sessionId));
            int written = 0;
            if (!user.isEmpty()) {
                memory.add(dev.langchain4j.data.message.UserMessage.from(user));
                written++;
            }
            if (!ai.isEmpty()) {
                // 前缀标明这不是模型自己说的话：避免下一轮模型把媒体结论当自己的自由回复改写
                memory.add(new dev.langchain4j.data.message.AiMessage(
                        MEDIA_MEMORY_AI_PREFIX + ai));
                written++;
            }
            return written;
        } catch (Exception e) {
            log.warn("媒体回合补写会话记忆失败: sessionId={} error={}", sessionId, e.getMessage());
            return 0;
        }
    }

    /** 媒体回合记忆：用户请求长度上限（超出截断——生图描述本身有用的是前段主体信息）。 */
    static final int MEDIA_MEMORY_USER_CHARS = 1000;
    /** 媒体回合记忆：结论文案长度上限（产物链接可能很长，留足）。 */
    static final int MEDIA_MEMORY_AI_CHARS = 600;
    /** 媒体回合记忆：结论前缀，标明该条是系统播报而非模型自由回复。 */
    static final String MEDIA_MEMORY_AI_PREFIX = "（已通过媒体生成链路执行）";

    /** 密钥形态：sk-/ghp_/xoxb- 等常见前缀 + 长串；平台通用而不是绑某家厂商。 */
    private static final java.util.regex.Pattern SECRET_PATTERN = java.util.regex.Pattern.compile(
            "\\b(?:sk|pk|rk|ghp|gho|ghs|xox[baprs]|AKIA|AIza)[-_][A-Za-z0-9_\\-]{12,}",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Bearer 后跟长串形态。 */
    private static final java.util.regex.Pattern BEARER_PATTERN = java.util.regex.Pattern.compile(
            "(?i)(bearer\\s+)[A-Za-z0-9._\\-]{12,}");

    /** 密钥脱敏（包内可见供单测）：记忆窗口每轮重放，明文凭证不能落进去。 */
    static String redactSecrets(String text) {
        if (text == null || text.isBlank()) {
            return text == null ? "" : text;
        }
        String masked = SECRET_PATTERN.matcher(text).replaceAll("***已脱敏***");
        return BEARER_PATTERN.matcher(masked).replaceAll("$1***已脱敏***");
    }

    private static String clampMemoryText(String text, int max) {
        if (text == null) {
            return "";
        }
        String t = text.strip();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    /**
     * provider 报上下文超限（context_length_exceeded 等）：给会话记忆置强制压缩信号，
     * 该会话下一次请求进来时先折叠再调模型——本地水位一概不估，只有 provider 的拒绝
     * 能暴露真实窗口水位。会话尚无记忆（本回合还没落任何消息）时为空操作。
     */
    public void markContextOverflow(String sessionId) {
        AutoCompactingChatMemory memory = memoryStore.get(sessionId);
        if (memory != null) {
            memory.markContextOverflow();
        }
    }

    /**
     * 回收某会话记忆中直注的图片 base64（用户停止等非正常收尾时调用）：
     * 正常轮次由 stripImageParts 在模型出 AiMessage 后回收，停止路径没有 AiMessage，
     * 需要显式兜底，否则 base64 钉在 UserMessage 里跨轮重放必然超窗。
     *
     * @return 实际回收的图片 part 数（0 = 窗口内无图）
     */
    public int evictSessionImageParts(String sessionId) {
        AutoCompactingChatMemory memory = memoryStore.get(sessionId);
        return memory != null ? memory.evictImageParts() : 0;
    }

    /**
     * 注入真实用量锚点（模型返回值）：压力锚 = input+output（压缩/降级触发），
     * 展示锚 = input-only（上下文占用展示）。会话尚无记忆时为空操作。
     * 单参重载两锚同值：只知总量的调用方与单测用。
     */
    public void updateRealUsage(String sessionId, long totalTokens) {
        updateRealUsage(sessionId, totalTokens, totalTokens);
    }

    /** 拆分口径重载：displayTokens ≤0 时只更新压力锚。 */
    public void updateRealUsage(String sessionId, long pressureTokens, long displayTokens) {
        AutoCompactingChatMemory memory = memoryStore.get(sessionId);
        if (memory != null) {
            memory.updateRealUsage(pressureTokens, displayTokens);
        }
    }

    @jakarta.annotation.PreDestroy
    public void shutdown() {
        cleanupScheduler.shutdownNow();
    }

    // ==================== 压缩进度 / 上下文体量 ====================

    /**
     * 挂/摘某会话的压缩进度监听（流式链路进 hub 前挂上，流结束摘除）。记忆对象晚于监听创建
     * 也没关系：事件发出时才按会话 id 查监听。
     */
    public void setCompactionListener(String sessionId, AutoCompactingChatMemory.CompactionListener listener) {
        if (listener == null) {
            compactionListeners.remove(sessionId);
        } else {
            compactionListeners.put(sessionId, listener);
        }
    }

    /**
     * 挂/摘某会话记忆的进行中任务供给器（PLAN-LONG-TASK：流开工挂、收尾摘）。
     * 供给器先进会话键表（记忆可能尚未创建，{@link #memoryFor} 建记忆时回填），
     * 已存在的记忆立即同步。压缩发生时供给器才被调用——摘要由此带上当前回合的
     * 目标与进展，治"压缩摘要只写上一任务"的失忆。
     */
    public void setCurrentTaskSupplier(String sessionId, java.util.function.Supplier<String> supplier) {
        if (supplier == null) {
            currentTaskSuppliers.remove(sessionId);
        } else {
            currentTaskSuppliers.put(sessionId, supplier);
        }
        AutoCompactingChatMemory memory = memoryStore.get(sessionId);
        if (memory != null) {
            memory.setCurrentTaskSupplier(supplier);
        }
    }

    /**
     * 挂/摘某会话记忆的停止信号探针（叫停时压缩让路；同 {@link #setCurrentTaskSupplier} 的
     * 键表+回填模式）。null 即摘除（流收尾/同步路径解除后，手动压缩不再受残留信号影响）。
     */
    public void setStopCheck(String sessionId, java.util.function.BooleanSupplier check) {
        if (check == null) {
            memoryStopChecks.remove(sessionId);
        } else {
            memoryStopChecks.put(sessionId, check);
        }
        AutoCompactingChatMemory memory = memoryStore.get(sessionId);
        if (memory != null) {
            memory.setStopCheck(check);
        }
    }

    /**
     * 某会话当前记忆窗口的展示水位 token（真实用量锚点优先，legacy 估算兜底）：
     * usage 事件的 contextTokens（顶栏上下文占用）按它算。
     */
    public int contextTokens(String sessionId) {
        AutoCompactingChatMemory memory = memoryStore.get(sessionId);
        return memory == null ? 0 : memory.estimatedTokens();
    }

    /**
     * 某会话当前生效的上下文窗口 token（PLAN-CONTEXT-RING-OVER-100 复评 M2）：
     * 现读该会话当前绑定的模型档案（与压缩阈值同源：{@link #resolveSessionProfile}），
     * 档案未配窗口/非正时回退 {@link AutoCompactingChatMemory#FALLBACK_CONTEXT_WINDOW}。
     *
     * <p>不取「请求入口快照」：用户在回合中途切档案时，usage 事件仍下发旧档窗口，
     * 而服务端压缩已按新档阈值执行——分母与阈值错位，占用显示仍会假超 100%。
     */
    public long contextWindowOf(String sessionId) {
        ModelProfile profile = resolveSessionProfile(
                profileIdBySession.get(sessionId), profileCatalog, defaultProfile());
        Long window = profile == null ? null : profile.getContextWindow();
        return window == null || window <= 0
                ? AutoCompactingChatMemory.FALLBACK_CONTEXT_WINDOW
                : window;
    }

    /**
     * 某会话当前生效的模型档案（loadImage 读图模型的回退来源）。
     *
     * <p>与 {@link #contextWindowOf} 同源（{@link #resolveSessionProfile}）：会话未绑定档案时
     * 回退默认档案；指针失效/档案被删同样回退。
     */
    public ModelProfile sessionProfileOf(String sessionId) {
        return resolveSessionProfile(profileIdBySession.get(sessionId), profileCatalog, defaultProfile());
    }

    // ==================== 构建逻辑 ====================

    private static String cacheKey(String profileId, Family family, String mode) {
        return profileId + "|" + family.name() + "|" + mode;
    }

    /**
     * 解析默认档案：读 AiConfig 的 DB 指针；指针缺失/档案被删/DB 损坏时返回 null，
     * 由调用方构建 demo 模型兜底（与无凭证行为一致）。
     */
    private ModelProfile defaultProfile() {
        return aiConfig.defaultProfile();
    }

    /**
     * 解析会话生效档案：档案 id 为空/"default"、目录缺失或档案已被删时回退 fallback（默认档案）。
     * 供会话记忆按当前模型窗口算压缩阈值——恒用默认档案会在切换模型后算错阈值（1M 默认 + 128k 会话
     * 模型 → 阈值 62.9 万 tok 永不可达）。
     */
    static ModelProfile resolveSessionProfile(String profileId, ModelProfileCatalog catalog, ModelProfile fallback) {
        if (catalog == null || profileId == null || DEFAULT_PROFILE_ID.equals(profileId)) {
            return fallback;
        }
        ModelProfile p = catalog.findById(profileId);
        return p != null ? p : fallback;
    }

    private ChatModel chatModelOf(String profileId, ModelProfile profile) {
        if (profile != null) {
            return modelFactory.chatModelOf(profile);
        }
        // 默认档案：DB 指针解析，缺失时 demo 兜底
        ModelProfile def = defaultProfile();
        return def != null ? modelFactory.chatModelOf(def) : aiConfig.demoChatModel();
    }

    private StreamingChatModel streamingChatModelOf(String profileId, ModelProfile profile) {
        ModelProfile effective = profile != null ? profile : defaultProfile();
        if (effective != null) {
            StreamingChatModel m = modelFactory.streamingChatModelOf(effective);
            if (m != null) {
                return m;
            }
            // 档案关闭流式：不建流式 assistant（HiMateService 经 streamingCapable 先行降级）
            throw new IllegalStateException("档案已关闭流式: " + effective.getId());
        }
        return aiConfig.demoStreamingChatModel();
    }

    private Object buildSync(String profileId, ModelProfile profile, Family family) {
        log.info("构建同步 assistant: profile={} family={}", profileId, family);
        var builder = AiServices.builder(HiMateAssistant.class)
                .chatModel(chatModelOf(profileId, profile))
                // 默认 handler 会把「用户停止」当普通工具错误吞成回执给模型，循环多跑一跳、
                // onError 的 userStopped 收口分支永远收不到——改为穿透（见 handler 注释）
                .toolExecutionErrorHandler(UserStopPropagatingErrorHandler.INSTANCE)
                // 参数错误通道是独立扩展点，框架默认实现是重抛——模型吐畸形 JSON 参数会打倒整回合
                // （2026-12-26 JsonParseException 事故），改为回执让模型自纠
                .toolArgumentsErrorHandler(ToolArgumentsRecoveryHandler.INSTANCE)
                .chatMemoryProvider(id -> memoryFor(id.toString(), profileId));
        switch (family) {
            case CHAT -> {
                builder.chatRequestTransformer(roundCounting(baseTransformers()));
                // 内置 + MCP 工具统一由 McpFirstToolProvider 组装：MCP server 提供与内置同名的
                // 工具时 MCP 版本优先（内置遮蔽），且不再触发框架的重名冲突异常；每次 provideTools
                // 都取 McpManager 当前 provider，MCP 重载对已缓存 assistant 即时生效。
                List<Object> chatTools = builtinToolsFor(Family.CHAT);
                Set<String> chatToolNames = builtinToolNames(chatTools);
                // 出站垫片按目录把幻觉工具名（write_file→writeFile）直接归一执行；策略钩子兜底
                HallucinatedToolRecovery.registerKnownNames(chatToolNames);
                builder.toolProvider(toolProvider(chatTools))
                        .hallucinatedToolNameStrategy(HallucinatedToolRecovery.strategy(chatToolNames))
                        .maxToolCallingRoundTrips(tuningSettings.roundTripsFor("chat"))
                        // 同轮多个独立工具调用并发执行（同轮两个 Task 不再串行相加）
                        .executeToolsConcurrently(TOOL_CONCURRENCY_POOL);
            }
            case RESEARCH -> {
                List<Object> researchTools = builtinToolsFor(Family.RESEARCH);
                Set<String> researchToolNames = builtinToolNames(researchTools);
                HallucinatedToolRecovery.registerKnownNames(researchToolNames);
                builder.toolProvider(toolProvider(researchTools))
                        .hallucinatedToolNameStrategy(HallucinatedToolRecovery.strategy(researchToolNames))
                        .maxToolCallingRoundTrips(tuningSettings.roundTripsFor("research"))
                        .chatRequestTransformer(roundCounting(researchTransformers()));
            }
            case DOCQA -> builder.chatRequestTransformer(temperatureTransformer("docqa"));
            default -> throw new IllegalArgumentException("未知 assistant 家族：" + family);
        }
        return builder.build();
    }

    private Object buildStream(String profileId, ModelProfile profile, Family family) {
        log.info("构建流式 assistant: profile={} family={}", profileId, family);
        var builder = AiServices.builder(StreamingAssistant.class)
                .streamingChatModel(streamingChatModelOf(profileId, profile))
                // 同 buildSync：用户停止必须穿透默认 handler，否则停止后 agent 循环多跑一跳
                .toolExecutionErrorHandler(UserStopPropagatingErrorHandler.INSTANCE)
                // 同 buildSync：参数错误通道默认重抛，改为回执让模型自纠
                .toolArgumentsErrorHandler(ToolArgumentsRecoveryHandler.INSTANCE)
                .chatMemoryProvider(id -> memoryFor(id.toString(), profileId));
        if (family == Family.RESEARCH) {
            List<Object> researchTools = builtinToolsFor(Family.RESEARCH);
            Set<String> researchToolNames = builtinToolNames(researchTools);
            HallucinatedToolRecovery.registerKnownNames(researchToolNames);
            builder.toolProvider(toolProvider(researchTools))
                    .hallucinatedToolNameStrategy(HallucinatedToolRecovery.strategy(researchToolNames))
                    .maxToolCallingRoundTrips(tuningSettings.roundTripsFor("research"))
                    .chatRequestTransformer(roundCounting(researchTransformers()));
        } else {
            builder.chatRequestTransformer(roundCounting(baseTransformers()));
            // MCP 工具挂 CHAT 流式链路（同 buildSync：同名 MCP 优先，合并进同一工具列表）
            List<Object> chatTools = builtinToolsFor(Family.CHAT);
            Set<String> chatToolNames = builtinToolNames(chatTools);
            // 出站垫片按目录把幻觉工具名（write_file→writeFile）直接归一执行；策略钩子兜底
            HallucinatedToolRecovery.registerKnownNames(chatToolNames);
            builder.toolProvider(toolProvider(chatTools))
                    .hallucinatedToolNameStrategy(HallucinatedToolRecovery.strategy(chatToolNames))
                    .maxToolCallingRoundTrips(tuningSettings.roundTripsFor("chat"))
                    // 同轮多个独立工具调用并发执行（同轮两个 Task 不再串行相加）
                    .executeToolsConcurrently(TOOL_CONCURRENCY_POOL);
        }
        return builder.build();
    }

    /**
     * chat 链路基础 transformer（会话感知 BiFunction）：技能清单/用户记忆/指定技能每轮应用；
     * 项目上下文与推理强度按 memoryId（= sessionId）取值——langchain4j 流式多轮的第 2+ 轮
     * 请求构建跑在 HTTP 客户端回调线程上，ThreadLocal 会话态在那里不可见（曾导致多轮
     * 对话从第 2 轮起丢失项目文档注入与推理强度），会话键表/memoryId 是唯一可靠通道。
     */
    private ChatRequestTransformer baseTransformers() {
        UnaryOperator<dev.langchain4j.model.chat.request.ChatRequest> shared = composeTransformers(
                skillAppendingTransformer(),
                userMemoryAppendingTransformer());
        return (request, memoryId) -> {
            String sessionId = memoryId == null ? null : memoryId.toString();
            var next = shared.apply(request);
            String docs = sessionId == null ? "" : projectDocs.sectionFor(sessionId);
            if (!docs.isEmpty()) {
                next = appendSystemSection(next, docs);
            }
            // 任务目标锚点（PLAN-CONTEXT-ANCHOR L3）：活跃回合的任务链目标每轮随出站请求注入
            // system——记忆窗口里的一切驱逐（硬裁/压缩/占位降级）都动不到它，长任务与续跑的
            // 模型永远看得见原始目标。时间线图事故：目标只活在第一条 user 消息里，一次硬裁
            // 就蒸发，turn2 拿着 127K 上下文把「画图」漂移成了文档摘要报告。只在干活期间注入
            // （无活跃回合返回 null），闲聊会话零噪音。查询轻（索引表主键级，每轮一次）。
            String taskGoal = sessionId == null ? null : turnStore.activeTaskGoal(sessionId);
            if (taskGoal != null) {
                next = appendSystemSection(next, "【当前任务】" + taskGoal
                        + "\n（长任务或续跑时以此为纲，勿偏离；工具轮数预算有限，过半请收敛产出，阶段性成果尽早落盘）");
            }
            // 任务清单读回（PLAN-DURABLE-IMPROVEMENTS P0-1，G1 缺口；PLAN-TASK-RAIL 改批次）：
            // todo_write 落库的当前批清单每轮随出站请求注入 system——否则清单只活在写入当轮的
            // 上下文里，记忆压缩/窗口滚动后模型失忆，重复建清单、漏做已列任务。空清单零注入
            // （闲聊会话不增加噪音）；封批历史不注入（旧批只读，模型不操作历史）。
            if (sessionId != null) {
                String todosSection = TodoTools.promptSection(todoTools.currentBatchItems(sessionId));
                if (!todosSection.isEmpty()) {
                    next = appendSystemSection(next, todosSection);
                }
            }
            // 对话模式锚点（PLAN-CAPABILITY-UPGRADES 二）：ask/plan 档每轮注入只答约束。
            // craft 无注入零噪音。模式是会话粘滞值（app_config），工具门与这里读同一来源。
            String chatMode = sessionId == null ? null : chatModeService.modeOf(sessionId);
            if (top.dddpeter.himate.chat.ChatModeService.ASK.equals(chatMode)) {
                next = appendSystemSection(next, """
                        【对话模式：ask（只答不干）】
                        本轮用户只想问问题。不要执行任何写操作：不写文件、不改文件、不跑本地命令、不生成图片/媒体。
                        只读取必要的信息后直接回答。用户没有让你动手时，安静当顾问。""");
            } else if (top.dddpeter.himate.chat.ChatModeService.PLAN.equals(chatMode)) {
                next = appendSystemSection(next, """
                        【对话模式：plan（先规划后执行）】
                        本轮不要执行任何写操作（不写文件、不跑本地命令、不生成媒体）。先用只读工具做必要的调研，
                        然后输出一份可执行的方案：Markdown 清单（目标 / 步骤 / 涉及文件或命令 / 风险），
                        末尾带一份 `- [ ]` 执行清单，以「—— 计划结束 ——」一行收尾。计划完成后系统会自动把
                        正文存档到项目 docs/plans/（文件名带时间戳），用户确认执行时可直接引用该存档路径。""");
            }
            // 回合级工作阶段（PLAN-AUTO-PLAN-EXECUTE T1）：规划/执行阶段注入整段指引，
            // auto 阶段只在自由执行模式下给一句轻引导（ask/plan 档有自己的约束，不叠加）
            if (sessionId != null && workStageService != null) {
                boolean freeMode = top.dddpeter.himate.chat.ChatModeService.CRAFT.equals(chatMode);
                String stageGuidance = workStageService.promptSection(sessionId, freeMode);
                if (!stageGuidance.isEmpty()) {
                    next = appendSystemSection(next, stageGuidance);
                }
            }
            String effort = sessionId == null ? null : effortBySession.get(sessionId);
            if (effort != null) {
                next = withReasoningEffort(next, effort);
            }
            // 用户指定技能强制注入：会话键表读取（第 2+ 轮回调线程上 ThreadLocal 不可见）
            // 请求未指定技能时套用「默认技能」（设置 → 技能里配置，如新会话自动进入 ADHD 模式）；
            // 用户显式指定的技能优先于默认——显式选择即覆盖默认，避免叠加撑爆上下文
            var forcedSkills = sessionId == null ? null : forcedSkillsBySession.get(sessionId);
            if (forcedSkills == null || forcedSkills.isEmpty()) {
                var defaults = skillRegistry.effectiveDefaults();
                if (!defaults.isEmpty()) {
                    next = appendForcedSkills(next, defaults);
                }
            } else {
                next = appendForcedSkills(next, forcedSkills);
            }
            // 用户插话（生成中补充指示）：追加在出站请求尾部，**每轮都带**直到流收尾清理。
            // transformer 在框架 replaceLast（出站最后一条 UserMessage 被换回原始消息）之后
            // 应用，插话不会被吞；同时写入会话记忆（方案 A），后续每轮可见。
            // 追加即置 consumed：该插话本轮真实到达模型（流收尾只对未消费的走未送达事件）
            var interjections = sessionId == null ? null : pendingInterjections.get(sessionId);
            if (interjections != null) {
                // 方案 A（PLAN-INTERJECT-MEMORY-PERSIST）：插话同步写入会话记忆——此前只挂出站
                // 请求尾部一轮，模型口头答应后第 3 轮起插话从上下文蒸发，凭原始指令继续干活。
                // 写进记忆后插话成为真实 user message，后续每轮可见、压缩按正常消息折叠。
                // 记忆窗口可能已被 TTL 清理（memory == null）：静默跳过，不炸回合。
                AutoCompactingChatMemory memory = sessionId == null ? null : memoryStore.get(sessionId);
                for (InterjectionEntry entry : interjections) {
                    // 注入即消费：只送一轮——同一条插话每轮重放会浪费 token 并诱发模型重复确认
                    if (entry.consumed().get()) {
                        continue;
                    }
                    next = appendMessage(next,
                            dev.langchain4j.data.message.UserMessage.from(entry.text()));
                    entry.consumed().set(true);
                    if (memory != null) {
                        persistInterjection(memory, entry.text());
                    }
                }
            }
            return next;
        };
    }

    /**
     * 插话写入会话记忆（方案 A，PLAN-INTERJECT-MEMORY-PERSIST）：末尾已是 UserMessage 时
     * 合并进同一条（防 user→user 连续两条——Anthropic 适配器不合并，API 会 400），
     * 否则追加新 UserMessage。合并保留原文本在前、插话在后，模型读到的顺序与对话时序一致。
     */
    private static void persistInterjection(AutoCompactingChatMemory memory, String text) {
        memory.appendOrMergeUserMessage(dev.langchain4j.data.message.UserMessage.from(text));
    }

    /** 出站请求追加一条消息（重建 ChatRequest；messages 不可变）。 */
    private static dev.langchain4j.model.chat.request.ChatRequest appendMessage(
            dev.langchain4j.model.chat.request.ChatRequest request, dev.langchain4j.data.message.ChatMessage extra) {
        java.util.List<dev.langchain4j.data.message.ChatMessage> messages =
                new java.util.ArrayList<>(request.messages());
        messages.add(extra);
        return dev.langchain4j.model.chat.request.ChatRequest.builder()
                .messages(messages)
                .parameters(request.parameters())
                .build();
    }

    /** 调研链路：温度档位 transformer 先行，再走会话感知基础链。 */
    private ChatRequestTransformer researchTransformers() {
        UnaryOperator<dev.langchain4j.model.chat.request.ChatRequest> temperature = temperatureTransformer("research");
        var base = baseTransformers();
        return (request, memoryId) -> base.apply(temperature.apply(request), memoryId);
    }

    /**
     * 轮次计数包装：langchain4j 对 agent 循环**每一轮**都重新应用 BiFunction 形式的
     * transformer，每轮请求构建前经 {@link AgentRoundTracker#bump} 自增并向流推送 round
     * 事件（先于该轮任何 token）；未注册会话（同步路径/未接入链路）静默放行。
     */
    private ChatRequestTransformer roundCounting(ChatRequestTransformer chain) {
        return (request, memoryId) -> {
            roundTracker.bump(memoryId);
            // 真停止·物理掐断的归属锚点：transformer 与该轮 chat 同线程顺序执行（含第 2+ 轮
            // 跑在 HTTP 回调线程上的场景），StopCapableHttpClient 在 execute 入口消费本标记，
            // 把在途 LLM 流登记到 memoryId 会话名下——cancelStream 才够得着它
            llmCancellation.armCurrent(memoryId);
            // 用量归属（PLAN-DURABLE-IMPROVEMENTS P1-6）：llm_call_stats 每行记到会话/活跃
            // 回合名下。同线程顺序执行（与上面 armCurrent 同款通道），ThreadLocal 经
            // LlmCallLogListener.setCurrent 传入、onRequest 读走即清；无活跃回合（闲聊）
            // turnId 记 null。memoryId（= sessionId）是回调线程上唯一可靠会话通道。
            String sid = memoryId == null ? null : memoryId.toString();
            var activeTurn = sid == null ? null : turnStore.findActiveBySession(sid);
            top.dddpeter.himate.llm.LlmCallLogListener.setCurrent(sid, activeTurn == null ? null : activeTurn.id());
            return chain.apply(request, memoryId);
        };
    }

    /** 注入单条技能全文的字符上限（技能全文应短小精炼，超大技能截断防撑爆上下文）。 */
    private static final int FORCED_SKILL_CHARS = 32000;
    /** 技能注入总字符上限（评审 D1）：默认技能可配多个，无上限时每轮请求膨胀无界。超限技能本轮跳过，模型可 loadSkill 调用。 */
    private static final int FORCED_SKILL_TOTAL_CHARS = 64_000;

    /**
     * 用户指定技能强制注入：把请求里用户主动选择的技能 SKILL.md 全文追加进 system message。
     * 与清单注入的区别：清单只给名称+描述由模型自行判断是否 loadSkill；这里直接注入全文，
     * 不依赖模型判断。每次请求实时读取（技能启停/重扫即时生效），agent 循环每轮都注入。
     * 注：未显式选择技能的会话走「默认技能」，同样经此注入（作用面 = 所有未指定技能的会话，非仅新会话）。
     */
    private dev.langchain4j.model.chat.request.ChatRequest appendForcedSkills(
            dev.langchain4j.model.chat.request.ChatRequest request, java.util.List<String> names) {
        StringBuilder sb = new StringBuilder("【用户指定技能（最高优先级）】\n");
        sb.append("用户在发送本条消息时明确选择了以下技能。请先遵循技能全文中的指令执行任务；")
          .append("指令与技能清单中的同名技能一致，无需再调用 loadSkill：\n");
        boolean any = false;
        int total = 0;
        int skipped = 0;
        for (String name : names) {
            // loadBody：未安装/未启用/读取失败返回 null，与 loadSkill 同语义
            String text = skillRegistry.loadBody(name);
            if (text == null) {
                continue;
            }
            int chars = Math.min(text.length(), FORCED_SKILL_CHARS);
            if (total + chars > FORCED_SKILL_TOTAL_CHARS) {
                skipped++;
                continue;
            }
            any = true;
            total += chars;
            sb.append("\n--- 技能：").append(name).append(" ---\n")
              .append(truncate(text, FORCED_SKILL_CHARS)).append('\n');
        }
        if (any && skipped > 0) {
            sb.append("\n（另有 ").append(skipped)
              .append(" 个技能因注入总量已达上限未加载，需要时调用 loadSkill）\n");
        }
        return any ? appendSystemSection(request, sb.toString()) : request;
    }

    /**
     * 推理强度覆盖（纯函数）：档位写入 OpenAI 参数（reasoning_effort 随请求发出）。
     * Anthropic 协议忽略该 OpenAI 专有参数，行为与未设置一致。档位来源是会话键表
     * （{@link #bindEffort}），不用 ThreadLocal——流式多轮第 2+ 轮在回调线程上读不到。
     */
    private static dev.langchain4j.model.chat.request.ChatRequest withReasoningEffort(
            dev.langchain4j.model.chat.request.ChatRequest request, String effort) {
        var params = dev.langchain4j.model.openai.OpenAiChatRequestParameters.builder()
                .overrideWith(request.parameters())
                .reasoningEffort(effort)
                .build();
        return dev.langchain4j.model.chat.request.ChatRequest.builder()
                .messages(request.messages())
                .parameters(params)
                .build();
    }

    // ==================== 会话级请求绑定（线程无关） ====================

    /** 每会话推理强度档位（请求期绑定，流收尾解除；key=sessionId）。 */
    private final ConcurrentHashMap<String, String> effortBySession = new ConcurrentHashMap<>();

    /**
     * 绑定某会话本次请求的推理强度（chat/chatStream 入口调用；effort 为空=清除绑定）。
     * 替代原 ThreadLocal 绑定：transformer 每轮（含 HTTP 回调线程上的第 2+ 轮）都能取到。
     */
    public void bindEffort(String sessionId, String effort) {
        if (effort == null || effort.isBlank()) {
            effortBySession.remove(sessionId);
        } else {
            effortBySession.put(sessionId, effort);
        }
    }

    /** 解除某会话的推理强度绑定（流收尾器/同步 finally 调用；幂等）。 */
    public void unbindEffort(String sessionId) {
        effortBySession.remove(sessionId);
    }

    /** 读取会话当前绑定的推理强度（无绑定返回 null）——仅用于用量展示（PLAN-FEISHU-STREAMING-CARD footer）。 */
    public String effortOf(String sessionId) {
        return effortBySession.get(sessionId);
    }

    // ==================== 生成中插话 ====================

    /**
     * 插话条目：{@code consumed} 由 transformer 在实际把该条追加进出站请求时置位——
     * 流收尾据此区分「模型已看到」与「最终作答轮注入、没有下一轮、从未到达模型」的插话。
     */
    /** source=false 用户插话（未送达时前端补发）；source=system 系统引导（预留来源，未消费时静默丢弃）。 */
    public record InterjectionEntry(String id, String text,
                                    java.util.concurrent.atomic.AtomicBoolean consumed, boolean system) {}

    /** 未送达插话：票据 id + 原文——前端按 id 对账，同文本多条插话不再误配。 */
    public record UndeliveredInterjection(String id, String text) {}

    /** 每会话待注入的插话队列（流收尾清理；transformer 每轮追加到出站请求尾部）。 */
    private final ConcurrentHashMap<String, java.util.Deque<InterjectionEntry>> pendingInterjections =
            new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicBoolean> interjectionGates =
            new ConcurrentHashMap<>();

    /**
     * 挂一条用户插话（生成中补充指示）：此后该会话**每一轮**出站请求尾部都携带，
     * 直到流收尾 {@link #clearInterjections} 清理。与写入 ChatMemory 的方式相比，
     * 出站追加不受 langchain4j replaceLast 影响，也不污染记忆序列。
     * 插话闸门：流收尾序已进入「摘队列」阶段（{@link #closeInterjectionGate} 已关）时拒绝——
     * 收尾的准入（hub 在）与摘队列之间存在竞态，迟到的插话既送不到模型也不再触发
     * undelivered 事件，静默消失即 KNOWN-ISSUE-INTERJECT-TAIL-RACE 根因；拒绝后
     * 调用方按 NO_ACTIVE_STREAM 处理，走补发链路。
     */
    public boolean injectInterjection(String sessionId, String text) {
        return injectInterjection(sessionId, newTicketId(), text);
    }

    /**
     * 带票据 id 挂一条用户插话（票据制）：id 由调用方（HiMateService.interject）生成并
     * 随 {@code interjected} 事件下发，前端气泡按 id 对账——同文本多条插话不再误配。
     * 闸门语义同 {@link #injectInterjection(String, String)}。
     */
    public boolean injectInterjection(String sessionId, String id, String text) {
        var gate = interjectionGates.get(sessionId);
        if (gate != null && !gate.get()) {
            return false;
        }
        pendingInterjections.computeIfAbsent(sessionId, k -> new java.util.concurrent.ConcurrentLinkedDeque<>())
                .add(new InterjectionEntry(id, text, new java.util.concurrent.atomic.AtomicBoolean(false), false));
        return true;
    }

    /** 插话票据 id（全局唯一，前端气泡按它对账）。 */
    public static String newTicketId() {
        return "ij-" + java.util.UUID.randomUUID();
    }

    /** 某会话当前待注入插话条数（TOO_MANY 上限判定用；无队列=0）。 */
    public int pendingInterjectionCount(String sessionId) {
        var q = pendingInterjections.get(sessionId);
        return q == null ? 0 : q.size();
    }

    /** 清空某会话的插话队列（流收尾器调用；幂等）。 */
    public void clearInterjections(String sessionId) {
        pendingInterjections.remove(sessionId);
    }

    /**
     * 插话闸门：新流开工即开（无条件 set true，覆盖旧流关闸后的残留 false——闸门条目
     * 生命周期跟随流，非按「开闸次数」计数）。此后 {@link #injectInterjection} 放行。
     */
    public void openInterjectionGate(String sessionId) {
        var gate = interjectionGates.computeIfAbsent(sessionId,
                k -> new java.util.concurrent.atomic.AtomicBoolean(true));
        gate.set(true);
    }

    /**
     * 插话闸门：CAS 关闸（true→false 只成功一次）。返回 false 表示闸门不存在或已被
     * 其他收尾方关闭（真死流不可再插话）。此后的 injectInterjection 一律拒绝。
     */
    public boolean closeInterjectionGate(String sessionId) {
        var gate = interjectionGates.get(sessionId);
        return gate != null && gate.compareAndSet(true, false);
    }

    /** 插话闸门条目摘除（流收尾末段调用；幂等）。关闸在先，条目清理在后。 */
    public void removeInterjectionGate(String sessionId) {
        interjectionGates.remove(sessionId);
    }

    /**
     * 是否存在从未到达模型的<b>用户</b>插话（方案 C 收尾判定用，PLAN-INTERJECT-MEMORY-PERSIST）。
     * system 引导类来源不算（未消费时静默丢弃，不触发续跑）。
     */
    public boolean hasUnconsumedInterjections(String sessionId) {
        var q = pendingInterjections.get(sessionId);
        if (q == null) {
            return false;
        }
        for (InterjectionEntry e : q) {
            if (!e.consumed().get() && !e.system()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 摘走并清空某会话插话队列，返回其中<b>从未到达模型</b>的文本（流收尾器调用；幂等）。
     * 最终作答轮注入的插话没有下一轮可携带，随队列清理会静默蒸发——这里挑出来交给
     * 调用方经 {@code interjection_undelivered} 事件下发，前端把气泡标记未送达并自动补发。
     */
    public java.util.List<UndeliveredInterjection> drainUnconsumedInterjections(String sessionId) {
        var deque = pendingInterjections.remove(sessionId);
        if (deque == null) {
            return java.util.List.of();
        }
        var unconsumed = new java.util.ArrayList<UndeliveredInterjection>();
        for (InterjectionEntry e : deque) {
            // system 引导类来源无下一轮时静默丢弃：不是用户输入，不走未送达补发
            if (!e.consumed().get() && !e.system()) {
                unconsumed.add(new UndeliveredInterjection(e.id(), e.text()));
            }
        }
        return java.util.List.copyOf(unconsumed);
    }

    // ==================== 工具预算进度 ====================

    /**
     * 工具预算进度快照：{@code [searchUsed, searchMax, fetchUsed, fetchMax]}，
     * 对应链路未生效时为 -1（前端按 -1 隐藏对应进度）。搜索预算只在调研链路挂载。
     */
    public int[] progressSnapshot(String sessionId) {
        int searchUsed = searchBudgetGuard != null ? searchBudgetGuard.used(sessionId) : -1;
        int searchMax = searchBudgetGuard != null ? searchBudgetGuard.maxSearches() : -1;
        int fetchUsed = webFetchTools != null ? webFetchTools.used(sessionId) : -1;
        int fetchMax = webFetchTools != null ? webFetchTools.maxFetches() : -1;
        return new int[]{searchUsed, searchMax, fetchUsed, fetchMax};
    }

    /**
     * 按链路温度覆盖请求参数：chatModel 只带 chat 档温度，research/docqa 需各自档位，
     * 通过 chatRequestTransformer 每次调用前改写，比新建多个模型实例更轻。
     */
    private UnaryOperator<dev.langchain4j.model.chat.request.ChatRequest> temperatureTransformer(String profile) {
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

    /** 顺序组合多个 transformer（按参数顺序依次应用）。 */
    @SafeVarargs
    private static UnaryOperator<dev.langchain4j.model.chat.request.ChatRequest> composeTransformers(
            UnaryOperator<dev.langchain4j.model.chat.request.ChatRequest>... transformers) {
        return request -> {
            for (var transformer : transformers) {
                request = transformer.apply(request);
            }
            return request;
        };
    }

    /**
     * 按链路家族收集内置工具对象（交给 {@link McpFirstToolProvider} 解析合并）。
     * 注册顺序与原 builder.tools(...) 逐一注册时一致；可空依赖（memoryTools、搜索）按原
     * register* 方法里的判空语义跳过。
     */
    private List<Object> builtinToolsFor(Family family) {
        List<Object> tools = new ArrayList<>();
        switch (family) {
            case CHAT -> {
                addIfPresent(tools, memoryTools);
                tools.add(skillTools);
                tools.add(userMemoryTools);
                tools.add(historyRecallTools);
                tools.add(shellTools);
                tools.add(fileTools);
                addIfPresent(tools, gitTools);
                tools.add(documentTools);
                tools.add(todoTools);
                tools.add(webFetchTools);
                tools.add(imageTools);
                tools.add(couponTools);
                tools.add(cronTools);
                addA2aTools(tools);
                addScoutTools(tools);
                addPlanSubmitTools(tools);
            }
            case RESEARCH -> {
                addSearchToolWithBudget(tools);
                addIfPresent(tools, memoryTools);
                tools.add(skillTools);
                tools.add(userMemoryTools);
                tools.add(historyRecallTools);
                tools.add(shellTools);
                tools.add(fileTools);
                addIfPresent(tools, gitTools);
                tools.add(documentTools);
                tools.add(todoTools);
                tools.add(webFetchTools);
                tools.add(imageTools);
                addA2aTools(tools);
                // 复杂任务（评审/排查/重构类）常被意图路由分到本链路，计划出口两条链路都要有
                addPlanSubmitTools(tools);
            }
            case DOCQA -> {
                // 无工具链路
            }
            default -> throw new IllegalArgumentException("未知 assistant 家族：" + family);
        }
        return List.copyOf(tools);
    }

    /** null 依赖跳过（ObjectProvider.getIfAvailable() 可能无 Bean）。 */
    private static void addIfPresent(List<Object> tools, Object tool) {
        if (tool != null) {
            tools.add(tool);
        }
    }

    /** A2A 出站工具条件注册（#15）：无启用的出站对端时不挂，避免每次会话白付工具 spec token。 */
    private void addA2aTools(List<Object> tools) {
        if (a2aTools != null && a2aClient != null && a2aClient.hasEnabledPeers()) {
            tools.add(a2aTools);
        }
    }

    /** Scout 委派工具条件注册（PLAN-SUBAGENT-MVP）：bean 缺失（测试环境）时跳过。 */
    private void addScoutTools(List<Object> tools) {
        if (scoutTools != null) {
            tools.add(scoutTools);
        }
    }

    /** 计划出口工具条件注册（PLAN-AUTO-PLAN-EXECUTE）：bean 缺失（测试环境）时跳过。 */
    private void addPlanSubmitTools(List<Object> tools) {
        if (planSubmitTools != null) {
            tools.add(planSubmitTools);
        }
    }

    /**
     * 反射收集内置工具的真实名清单（@Tool 无显式 name 时取方法名，如 writeFile），
     * 供 {@link HallucinatedToolRecovery} 做幻觉名归一校验；构建期执行一次
     * （assistant 按「档案×链路」缓存，重建频率低）。
     */
    private static Set<String> builtinToolNames(List<Object> tools) {
        return tools.stream()
                .flatMap(tool -> ToolSpecifications.toolSpecificationsFrom(tool).stream())
                .map(ToolSpecification::name)
                .collect(Collectors.toSet());
    }

    /**
     * 搜索工具带预算守卫：预算动态读 {@link AgentTuningSettings}，界面改研究预算下一轮
     * 研究生效；总闸未配时 webSearchTool 为 null，跳过。
     */
    private void addSearchToolWithBudget(List<Object> tools) {
        if (webSearchTool == null) {
            return;
        }
        if (searchBudgetGuard == null) {
            searchBudgetGuard = new GuardedSearchTool(webSearchTool,
                    tuningSettings::researchMaxSearchesOrDefault, CURRENT_SESSION_ID::get);
        }
        tools.add(searchBudgetGuard);
        log.debug("已纳入 GuardedSearchTool + 预算守卫 max={}", tuningSettings.researchMaxSearchesOrDefault());
    }

    // ==================== 文件写入确认 ====================

    /**
     * 挂/摘某会话文件写入的确认通知（流式链路进 hub 前挂上，流结束摘除；按会话持有，互不覆盖）。
     * 危险写入登记确认后，经此把 id 交给流式链路推成聊天窗口里的确认卡。
     */
    public void setFileConfirmNotifier(String sessionId, FileTools.ConfirmNotifier notifier) {
        fileTools.setConfirmNotifier(sessionId, notifier);
    }

    /**
     * 挂/摘某会话计划审批的确认通知（PLAN-AUTO-PLAN-EXECUTE；仅开启「计划需确认」时触发推卡）。
     * 计划出口工具未装配时静默跳过。
     */
    public void setPlanConfirmNotifier(String sessionId, FileTools.ConfirmNotifier notifier) {
        if (planSubmitTools != null) {
            planSubmitTools.setConfirmNotifier(sessionId, notifier);
        }
    }

    /**
     * 挂/摘某会话危险命令的确认通知（同文件写入同款机制；仅在黑名单命中时触发推卡）。
     */
    public void setShellConfirmNotifier(String sessionId, ShellTools.ConfirmNotifier notifier) {
        shellTools.setConfirmNotifier(sessionId, notifier);
    }

    // ==================== 会话记忆窗口 ====================

    AutoCompactingChatMemory memoryFor(String id, String profileId) {
        memoryLastAccess.put(id, System.currentTimeMillis());
        if (profileId != null) {
            profileIdBySession.put(id, profileId);
        }
        return memoryStore.computeIfAbsent(id, k -> {
            AutoCompactingChatMemory memory = new AutoCompactingChatMemory(
                    k,
                    ref -> new AutoCompactingChatMemory.ModelProfileRef(
                            resolveSessionProfile(profileIdBySession.get(k), profileCatalog, defaultProfile()),
                            modelFactory::chatModelOf, modelFactory::streamingChatModelOf),
                    compactThresholdTokens,
                    memoryCheckpointStore,
                    // 事件发出时才按会话查监听：记忆对象可能早于流式链路创建
                    event -> {
                        AutoCompactingChatMemory.CompactionListener listener = compactionListeners.get(k);
                        if (listener != null) {
                            listener.onCompaction(event);
                        }
                    });
            memory.bindStore(fileChatMemoryStore);
            // 回填开工时挂上的进行中任务供给器（首回合记忆此刻才创建，此前只能挂在键表里）
            memory.setCurrentTaskSupplier(currentTaskSuppliers.get(k));
            // 已读保护探针：窗口内读过文件时，压缩降级不碰 readFile 结果（治「读了又忘再读」）
            memory.setRecentReadProbe(() -> fileTools.wasReadRecently(k));
            // per-model 压缩覆盖：app_config JSON 现读（5s TTL 内由记忆侧缓存），坏 JSON 按无覆盖
            memory.setCompactionOverridesSupplier(() -> {
                String json = sessionMetaStore.getConfig(COMPACTION_OVERRIDES_DB_KEY);
                if (json == null || json.isBlank()) {
                    return null;
                }
                try {
                    return top.dddpeter.himate.memory.CompactionOverrides.parse(json);
                } catch (Exception e) {
                    log.warn("压缩覆盖 JSON 解析失败，按无覆盖处理: {}", e.getMessage());
                    return null;
                }
            });
            // 停止信号探针：键表回填（叫停时压缩让路，防回合线程被分钟级摘要占死）
            memory.setStopCheck(memoryStopChecks.get(k));
            // hook 改写读取时替换（PLAN-HOOKS-REWRITE）：模型历史里的 tool_use 参数与实际执行同参
            if (hookRewrites != null && hookRewrites.isEnabled()) {
                memory.setToolArgRewriter(toolUseId -> hookRewrites.lookup(k, toolUseId));
            }
            return memory;
        });
    }

    /**
     * scout 记忆窗口（独立于主会话）：只读侦察子智能体专用，记忆 id 前缀 scout-，
     * 与主会话记忆分表存放（FileChatMemoryStore 按 id 分目录）——子 agent 的中间过程
     * 不进主上下文，也不落 messages 表。
     */
    public AutoCompactingChatMemory scoutMemoryFor(String id, String profileId) {
        scoutMemoryLastAccess.put(id, System.currentTimeMillis());
        return scoutMemoryStore.computeIfAbsent(id, k -> {
            AutoCompactingChatMemory memory = new AutoCompactingChatMemory(
                    k,
                    ref -> new AutoCompactingChatMemory.ModelProfileRef(
                            resolveSessionProfile(profileId, profileCatalog, defaultProfile()),
                            modelFactory::chatModelOf, modelFactory::streamingChatModelOf),
                    compactThresholdTokens,
                    memoryCheckpointStore,
                    event -> { /* scout 无 SSE 监听 */ });
            memory.bindStore(fileChatMemoryStore);
            return memory;
        });
    }

    /**
     * 丢弃 scout 记忆窗口（PLAN-SUBAGENT-MVP P0-2）：scout 是一次性侦察，产物已落盘、
     * 摘要已回主 agent，记忆窗口没有复用价值——不删的话每次派生都留一个
     * {@code memory/scout-<uuid>.json}，磁盘只增不减。
     */
    public void discardScoutMemory(String scoutId) {
        if (scoutId == null) {
            return;
        }
        scoutMemoryStore.remove(scoutId);
        scoutMemoryLastAccess.remove(scoutId);
        try {
            fileChatMemoryStore.deleteMessages(scoutId);
        } catch (Exception e) {
            log.warn("scout 记忆文件清理失败: scoutId={} {}", scoutId, e.getMessage());
        }
    }

    /** 默认档案（可能为 null=无凭证，调用方需回退）。 */
    public ModelProfile defaultProfileOrNull() {
        return defaultProfile();
    }

    /**
     * 清理超过 TTL 未访问的会话记忆窗口，防止内存泄漏。
     *
     * <p><b>活跃会话不清</b>（2026-12-24 修复顶栏上下文占用显示 0）：{@code memoryLastAccess}
     * 只在请求入口（{@code memoryFor}）刷新，一个长任务（几十次工具循环、单回合十几分钟）在整个
     * 回合期间不再刷新——30 分钟 TTL 一到就把<b>正在使用</b>的记忆清掉，此后
     * {@link #contextTokens} 恒返回 0，前端只能按「占用未知」渲染成 0。
     * 判活跃取两个来源的较晚者（任一够新即视为在用）：
     * <ul>
     *   <li>{@code memoryLastAccess}：请求入口时间，覆盖普通问答；</li>
     *   <li>{@link AutoCompactingChatMemory#lastReadAt()}：记忆最后一次被读取（= 每跳 LLM 请求），
     *       覆盖长任务与工具循环——入口早走过，只有这里持续刷新。</li>
     * </ul>
     * 回合结束后不再有新打点，下一轮清理照常回收，不会变成永久免死。
     */
    private void cleanupExpiredMemory() {
        long now = System.currentTimeMillis();
        long ttlMs = MEMORY_TTL_MINUTES * 60 * 1000;
        int removed = 0;
        var it = memoryLastAccess.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            String sessionId = entry.getKey();
            long lastActive = entry.getValue();
            AutoCompactingChatMemory active = memoryStore.get(sessionId);
            if (active != null) {
                lastActive = Math.max(lastActive, active.lastReadAt());
            }
            if (now - lastActive > ttlMs) {
                memoryStore.remove(sessionId);
                profileIdBySession.remove(sessionId);
                it.remove();
                removed++;
            } else if (lastActive != entry.getValue()) {
                // 记忆读取时间更新：把入口时间戳一并推进，免得每轮清理重复比对
                memoryLastAccess.put(sessionId, lastActive);
            }
        }
        // scout 记忆同样按 TTL 清（一次性侦察，不常驻）
        var sit = scoutMemoryLastAccess.entrySet().iterator();
        while (sit.hasNext()) {
            var entry = sit.next();
            if (now - entry.getValue() > ttlMs) {
                scoutMemoryStore.remove(entry.getKey());
                sit.remove();
                removed++;
            }
        }
        if (removed > 0) {
            log.info("清理过期 memory: {} 个（剩余 {}）", removed, memoryStore.size());
        }
    }

    // ==================== prompt 注入（技能清单 + 用户记忆） ====================

    /** 注入 prompt 的 USER.md 字符上限（用户画像应短小）。 */
    private static final int USER_INJECT_CHARS = 4000;
    /** 注入 prompt 的 MEMORY.md 字符上限（超出截断，防止占满上下文窗口）。 */
    private static final int MEMORY_INJECT_CHARS = 8000;

    /** 把技能清单与用户记忆段落追加进 system message 的组合 transformer。 */
    private UnaryOperator<dev.langchain4j.model.chat.request.ChatRequest> skillAppendingTransformer() {
        // 每次请求实时取清单：assistant 实例是缓存的，构建时快照会让「启用/禁用/新装技能下一轮生效」落空。
        // promptSection 只遍历内存中的技能列表，不扫盘。
        return request -> {
            String section = skillRegistry.promptSection();
            return section.isEmpty() ? request : appendSystemSection(request, section);
        };
    }

    /**
     * 用户记忆段落：文件齐全注入内容；缺失注入访谈指令（画像/记忆文件可能在会话中途
     * 由工具首次创建，必须每次请求即时读取，不能在构建 assistant 时快照）。
     */
    private UnaryOperator<dev.langchain4j.model.chat.request.ChatRequest> userMemoryAppendingTransformer() {
        return request -> appendSystemSection(request, userMemorySection());
    }

    private String userMemorySection() {
        boolean hasUser = userMemoryStore.userExists();
        boolean hasMemory = userMemoryStore.memoryExists();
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
        sb.append("请在本次回复的开头，用一两个简短问题向用户了解缺失的信息；拿到明确信息后立即调用 saveUserProfile（写 USER.md）"
                + "与 saveMemory（写 MEMORY.md）创建缺失的文件，创建完成后不要再重复询问。\n");
        sb.append("用户不愿提供时如实跳过并正常对话，不要纠缠，也不要编造。");
        return sb.toString();
    }

    private static String truncate(String s, int maxChars) {
        return s.length() <= maxChars ? s : s.substring(0, maxChars) + "\n…（过长已截断）";
    }

    /** 把段落追加到请求的第一个 system message；无 system message 时置于消息列表首位。 */
    private static dev.langchain4j.model.chat.request.ChatRequest appendSystemSection(
            dev.langchain4j.model.chat.request.ChatRequest request, String section) {
        List<ChatMessage> updated = new ArrayList<>(request.messages().size() + 1);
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
}
