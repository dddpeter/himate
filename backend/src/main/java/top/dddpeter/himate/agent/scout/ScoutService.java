package top.dddpeter.himate.agent.scout;

import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.ToolService;
import dev.langchain4j.service.tool.ToolExecutor;
import top.dddpeter.himate.config.ToolRepetitionGuard;
import top.dddpeter.himate.hooks.HookToolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.config.AgentTuningSettings;
import top.dddpeter.himate.config.ModelFactory;
import top.dddpeter.himate.model.ModelProfile;
import top.dddpeter.himate.service.AssistantRegistry;
import top.dddpeter.himate.service.ModelProfileCatalog;
import top.dddpeter.himate.tools.FileTools;
import top.dddpeter.himate.web.WebFetchTools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Scout 编排服务（PLAN-SUBAGENT-MVP P0-2）：spawn 并行只读侦察子智能体。
 *
 * <p>职责：容量闸（默认 4 路并发）、单路超时（默认 180s）、状态机（内存态，不落库）、
 * 摘要截断（≤2000 字符，首尾保留）。
 *
 * <p>设计约束（对齐 plan）：
 * <ul>
 *   <li>子 agent 用独立 AiServices 实例 + 独立记忆 id（前缀 scout-，FileChatMemoryStore 天然按 id 分目录）；</li>
 *   <li>工具面只有只读：FileTools 的 readFile/listDir/grep + WebFetchTools——复用主 bean，
 *       但按方法名白名单过滤（{@link #READONLY_FILE_TOOLS}），写类工具在 schema 层就不存在，
 *       不靠 system prompt 软约束；白名单/停止检查/输出预算天然一致，不新增安全面；</li>
 *   <li>不落 messages 表（不写 SessionMessageStore）、不碰会话锁（tryLockSession 只护主会话）、
 *       不占主回合轮数（独立 maxToolCallingRoundTrips = scout 档）；</li>
 *   <li>同步阻塞式 join：spawn 调用方（主 agent 工具循环）等结果——MVP 简化，
 *       不做 dsh 式 wait_agent 收件箱。</li>
 * </ul>
 *
 * <p>依赖方向：ScoutService → AssistantRegistry（构造注入，{@code @Lazy} 延迟解析）；
 * AssistantRegistry → ScoutTools（字段注入）。两侧构成环，靠 @Lazy 打断：
 * AssistantRegistry 实例化时 ScoutTools 尚未就绪，scout 首次实际使用 AssistantRegistry
 * 时才会真正解析出实例。
 */
@Component
public class ScoutService {

    private static final Logger log = LoggerFactory.getLogger(ScoutService.class);

    /** scout 记忆 id 前缀：FileChatMemoryStore 按 id 分目录，与主会话天然隔离。 */
    static final String MEMORY_ID_PREFIX = "scout-";
    /** worker（可写档）记忆 id 前缀：同样独立目录，与 scout 也不混。 */
    static final String WORKER_MEMORY_ID_PREFIX = "worker-";
    /** 摘要字符上限：超限首尾保留（错误信息通常在尾部，与前端 truncateToolOutput 口径一致）。 */
    static final int SUMMARY_MAX_CHARS = 2000;
    /** 可写档报告字符上限：worker 要报改动清单 + 验证结果，比只读摘要宽。 */
    static final int WORKER_REPORT_MAX_CHARS = 4000;
    /** 默认并发上限（只读档执行池大小）。 */
    static final int DEFAULT_MAX_CONCURRENT = 4;
    /** 可写档默认并发上限（2026-12-25 师兄拍板 3 路）。 */
    static final int DEFAULT_WRITABLE_MAX_CONCURRENT = 3;
    /** 可写档默认单路超时秒（2026-12-25 师兄拍板 500s：写文件 + 跑构建比读文件慢）。 */
    static final int DEFAULT_WRITABLE_TIMEOUT_SECONDS = 500;
    /** 已完成记录保留上限：超限清最早的，防无界增长。 */
    static final int MAX_FINISHED = 100;
    /** 产物目录：默认 ~/.himate/scout，可用环境变量 HIMATE_SCOUT_DIR 覆盖。 */
    static final String ARTIFACT_DIR_ENV = "HIMATE_SCOUT_DIR";
    /**
     * scout 可见的 FileTools 方法白名单（@Tool 方法名 = 运行时工具名）。
     * FileTools bean 同时含 writeFile/editFile/editFileBatch，整 bean 注入会把写能力暴露给子 agent，
     * 违背 plan §2.1「不给 write_file/edit_file/executeCommand」契约——这里在 schema 层过滤掉。
     */
    static final java.util.Set<String> READONLY_FILE_TOOLS = java.util.Set.of("readFile", "listDir", "grep");
    /**
     * 可写档可见的 FileTools 方法白名单：只读三件套 + 三个写工具。
     * 写工具在 schema 层就给出去——不给才是「有能耐但不使」的假约束。
     */
    static final java.util.Set<String> WRITABLE_FILE_TOOLS = java.util.Set.of(
            "readFile", "listDir", "grep", "writeFile", "editFile", "editFileBatch");
    /**
     * 可写档可见的 ShellTools 方法白名单：同步命令 + 后台命令 + 结果查询。
     * 危险命令仍走 ShellTools 自身的黑名单门与人工确认（memoryId = 主会话 id，门照旧生效）。
     */
    static final java.util.Set<String> WRITABLE_SHELL_TOOLS = java.util.Set.of(
            "executeCommand", "executeCommandBackground", "checkJob");
    /**
     * 两档都可见的 GitTools 只读方法白名单（2026-12-30 编程场景优化）：
     * 独立 review 的输入源——子代理自己跑 gitStatus/gitDiff/gitLog 看本次改动，
     * 不依赖主 agent 把 diff 贴进 prompt。gitStage/gitCommit/gitPush 不在名单内，
     * 子代理不碰提交链路（提交纪律归主 agent，见 CODING_GUIDE 第 6 条）。
     */
    static final java.util.Set<String> GIT_READONLY_TOOLS = java.util.Set.of(
            "gitStatus", "gitDiff", "gitLog");

    /**
     * 子代理档位。
     *
     * <p>{@link #READONLY} 只读侦察（既有）；{@link #WRITABLE} 可写执行档——
     * 工具面含写文件与本地命令，但确认卡/只读模式门/停止信号仍按主会话判定。
     */
    public enum Tier {
        /** 只读侦察：查代码、读文档、搜网页，不改任何东西。 */
        READONLY,
        /** 可写执行：改文件、跑命令并自验。 */
        WRITABLE
    }

    private final ModelFactory modelFactory;
    private final ModelProfileCatalog profileCatalog;
    private final AgentTuningSettings tuningSettings;
    private final AssistantRegistry assistantRegistry;
    private final FileTools fileTools;
    private final ObjectProvider<WebFetchTools> webFetchToolsProvider;

    /** 单路侦察记录（内存态，不落库）。 */
    public record ScoutRun(String scoutId, String task, String status,
                           String summary, long durationMs, String error, String artifactPath) {
    }

    /** 产物目录：环境变量 HIMATE_SCOUT_DIR 优先，否则 ~/.himate/scout。 */
    static Path artifactDir() {
        String env = System.getenv(ARTIFACT_DIR_ENV);
        Path dir = env == null || env.isBlank()
                ? Paths.get(System.getProperty("user.home"), ".himate", "scout")
                : Paths.get(env);
        try {
            Files.createDirectories(dir);
            return dir;
        } catch (IOException e) {
            log.warn("scout 产物目录不可用: {}", dir, e);
            return null;
        }
    }

    /** 原文落盘（失败不阻断，返回 null）。 */
    private String writeArtifact(String scoutId, String task, String summary) {
        Path dir = artifactDir();
        if (dir == null || summary == null) {
            return null;
        }
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        // 文件名前缀跟 id 前缀走（scout-/worker-），后缀剥掉前缀只留 uuid 段
        String prefix = scoutId.startsWith(WORKER_MEMORY_ID_PREFIX)
                ? WORKER_MEMORY_ID_PREFIX : MEMORY_ID_PREFIX;
        Path file = dir.resolve(prefix + stamp + "-" + scoutId.substring(prefix.length()) + ".md");
        String title = prefix.equals(WORKER_MEMORY_ID_PREFIX) ? "Worker 执行报告" : "Scout 侦察原文";
        String body = "# " + title + "\n\n- 时间：" + LocalDateTime.now()
                + "\n- 子代理 id：" + scoutId + "\n\n## 任务\n\n" + task + "\n\n## 结果\n\n" + summary + "\n";
        try {
            Files.writeString(file, body, StandardCharsets.UTF_8);
            return file.toString();
        } catch (IOException e) {
            log.warn("scout 产物落盘失败: {}", file, e);
            return null;
        }
    }

    /** 在途并发计数（只读档）。 */
    private final AtomicInteger running = new AtomicInteger();
    /** 在途并发计数（可写档）——与只读档分开算：可写档并发改文件风险更高，闸门独立。 */
    private final AtomicInteger writableRunning = new AtomicInteger();
    /** 已完成的最近记录（供 status 查询；容量有界）。 */
    private final Map<String, ScoutRun> finished = new ConcurrentHashMap<>();
    /**
     * 执行池容量（只读档）。按 db 可配上限铺，不按默认闸门（4）铺：
     * 闸门在 db 里可调到 16，池若只铺 4，第 5 路起直接「执行池已满」被拒——闸门形同虚设。
     */
    static final int POOL_SIZE = 16;

    /**
     * 可写档执行池容量（与只读档同口径）。
     */
    static final int WRITABLE_POOL_SIZE = 16;

    /**
     * 执行池：daemon 线程，应用退出即消亡。
     *
     * <p>池大小按 db 可配上限（16）铺，不按默认闸门（4）铺：闸门在 db 里可调到 16，
     * 池若只铺 4，第 5 路起直接「执行池已满」被拒——<b>并发上限形同虚设</b>。
     * 线程按需创建，铺大只是留余量。
     */
    private final ExecutorService pool = Executors.newFixedThreadPool(POOL_SIZE, r -> {
        Thread t = new Thread(r, "scout-worker");
        t.setDaemon(true);
        return t;
    });
    /**
     * 可写档执行池：与只读档分开，避免可写任务把侦察位占满（反之亦然）。
     *
     * <p>池大小按 db 可配上限（16）铺，实际并发闸另算（默认 3）——线程按需创建，
     * 铺大只是留出余量，避免 db 把闸门调高时撞到池满被拒（那会让「并发上限」形同虚设）。
     */
    private final ExecutorService writablePool = Executors.newFixedThreadPool(WRITABLE_POOL_SIZE, r -> {
        Thread t = new Thread(r, "subagent-writer");
        t.setDaemon(true);
        return t;
    });

    /**
     * 本地命令工具（可写档用）。字段注入：不占构造器参数（保持既有构造点与测试兼容）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.tools.ShellTools shellTools;
    /**
     * Git 工具（两档只读三件套用）。字段注入同上；缺失时降级不挂 git 工具（隔离测试实例）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.tools.GitTools gitTools;
    /**
     * 对话模式服务（可写档派发前查主会话是否只读档）。字段注入同上。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.chat.ChatModeService chatModeService;
    /**
     * 回合级工作阶段（可写档派发前查主会话是否处于规划阶段）。字段注入同上。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.chat.WorkStageService workStageService;
    /**
     * 工具调用统计（可写档的写操作必须留审计痕迹）。字段注入同上；缺失时不做统计。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.db.LlmUsageStatsStore usageStatsStore;

    /**
     * Hook 策略闸（可写档工具面必须过闸）。字段注入同上；缺失时零包装（无配置/测试）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.hooks.HookService hookService;

    /**
     * 子代理过程事件桥工厂（PLAN-SUBAGENT-VISUAL）：把子代理的 turns 与工具调用
     * 转发到主会话 SSE，前端渲染成独立折叠组。缺失时不做转发（照旧只落库审计）。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.service.SubagentEventBridgeFactory bridgeFactory;

    public ScoutService(ModelFactory modelFactory,
                        ModelProfileCatalog profileCatalog,
                        AgentTuningSettings tuningSettings,
                        @Lazy AssistantRegistry assistantRegistry,
                        FileTools fileTools,
                        ObjectProvider<WebFetchTools> webFetchToolsProvider) {
        this.modelFactory = modelFactory;
        this.profileCatalog = profileCatalog;
        this.tuningSettings = tuningSettings;
        this.assistantRegistry = assistantRegistry;
        this.fileTools = fileTools;
        this.webFetchToolsProvider = webFetchToolsProvider;
    }

    /**
     * 并发闸判定（包内可见供单测）：在途数达到上限即拒。
     * 上限来自 {@link AgentTuningSettings#scoutMaxConcurrentOrDefault()}（db 可配，默认 4）。
     */
    boolean admit(int limit) {
        return running.get() < limit;
    }

    /** 在途并发数（包内可见供单测）。 */
    int runningCount() {
        return running.get();
    }

    /**
     * 派生一路侦察并阻塞等结果（主 agent 工具循环内调用）。
     *
     * @param task      侦察任务描述（主 agent 写的自然语言）
     * @param profileId 模型档案 id（null/空 = 跟随默认档案；侦察可用便宜模型）
     * @return 结果记录（status: done/timeout/failed/rejected）
     */
    public ScoutRun spawn(String task, String profileId) {
        return spawn(task, profileId, null);
    }

    /**
     * 派生只读侦察（带主会话 id，用于过程事件转发）。
     *
     * @param sessionId 主会话 id；null 时不做 SSE 转发（只落库审计）
     */
    public ScoutRun spawn(String task, String profileId, String sessionId) {
        int limit = tuningSettings.scoutMaxConcurrentOrDefault();
        if (!admit(limit)) {
            return new ScoutRun(null, task, "rejected", null, 0,
                    "侦察并发已达上限 " + limit + "，请等待在途侦察完成或合并任务后再派生", null);
        }
        String scoutId = MEMORY_ID_PREFIX + UUID.randomUUID();
        running.incrementAndGet();
        long start = System.currentTimeMillis();
        // 事件桥在此建（而非 buildAssistant 内）：终态事件要在 finish 时发，得拿得到引用
        var bridge = bridgeFactory == null ? null
                : bridgeFactory.bridgeFor(sessionId, scoutId,
                        top.dddpeter.himate.service.SubagentEventBridge.TIER_SCOUT);
        try {
            ScoutAssistant assistant = buildAssistant(profileId, scoutId, bridge);
            Callable<String> call = () -> assistant.scout(scoutId, task);
            Future<String> future = pool.submit(call);
            int timeoutSec = tuningSettings.scoutTimeoutSecondsOrDefault();
            String summary;
            try {
                summary = future.get(timeoutSec, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                return finish(bridge, new ScoutRun(scoutId, task, "timeout", null,
                        System.currentTimeMillis() - start, "侦察超时（" + timeoutSec + "s）", null));
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                return finish(bridge, new ScoutRun(scoutId, task, "failed", null,
                        System.currentTimeMillis() - start, String.valueOf(cause.getMessage()), null));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                future.cancel(true);
                return finish(bridge, new ScoutRun(scoutId, task, "failed", null,
                        System.currentTimeMillis() - start, "被中断", null));
            }
            return finish(bridge, new ScoutRun(scoutId, task, "done", truncateSummary(summary),
                    System.currentTimeMillis() - start, null, writeArtifact(scoutId, task, summary)));
        } catch (RejectedExecutionException e) {
            return finish(bridge, new ScoutRun(scoutId, task, "rejected", null, 0, "执行池已满", null));
        } finally {
            running.decrementAndGet();
        }
    }

    /**
     * 派生一路可写执行子智能体并阻塞等结果（PLAN-WRITABLE-SUBAGENT）。
     *
     * <p><b>身份语义（与只读档的关键差异）</b>：
     * <ul>
     *   <li><b>工具 memoryId = 主会话 sessionId</b>——框架把 @MemoryId 形参当 chatMemoryId，
     *       而 @ToolMemoryId 注入的就是 chatMemoryId，故工具侧拿到的是主会话 id：
     *       确认卡挂主会话、只读模式门查主会话、相对路径按主会话项目解析、停止信号可中断。</li>
     *   <li><b>记忆窗口 id = worker-&lt;uuid&gt;</b>——chatMemoryProvider 是闭包，
     *       <b>忽略框架传入的 id</b>、自己返回独立记忆窗口：子 agent 的中间过程不进主上下文、
     *       不落 messages 表。</li>
     * </ul>
     *
     * @param task      执行任务描述（主 agent 写的自然语言）
     * @param profileId 模型档案 id（null/空 = 跟随默认档案）
     * @param sessionId 主会话 id（工具侧身份来源；null = 无会话上下文，工具门按无会话放行）
     * @return 结果记录（status: done/timeout/failed/rejected）
     */
    public ScoutRun spawnWritable(String task, String profileId, String sessionId) {
        // 派发前先查主会话模式：只读档（ask/plan）下派可写子代理必被工具层逐个拦回，
        // 早拒省一次模型调用 + 一份落空的报告
        String modeDenial = writableModeDenial(sessionId);
        if (modeDenial != null) {
            return new ScoutRun(null, task, "rejected", null, 0, modeDenial, null);
        }
        int limit = writableLimit();
        // 并发闸用 CAS 循环占位（ROADMAP 项 5 附带发现项）：先读后加非原子，
        // 同轮并发派发会多放进一两路，超出配置的上限。
        if (!acquireWritableSlot(limit)) {
            return new ScoutRun(null, task, "rejected", null, 0,
                    "可写子代理并发已达上限 " + limit + "，请等待在途任务完成或合并任务后再派发", null);
        }
        String workerId = WORKER_MEMORY_ID_PREFIX + UUID.randomUUID();
        long start = System.currentTimeMillis();
        // 事件桥在此建：终态事件要在收尾时发，得拿得到引用
        var bridge = bridgeFactory == null ? null
                : bridgeFactory.bridgeFor(sessionId, workerId,
                        top.dddpeter.himate.service.SubagentEventBridge.TIER_WORKER);
        try {
            WorkerAssistant assistant = buildWritableAssistant(profileId, workerId, bridge);
            Callable<String> call = () -> assistant.work(sessionId, task);
            Future<String> future = writablePool.submit(call);
            int timeoutSec = writableTimeoutSeconds();
            String report;
            try {
                report = future.get(timeoutSec, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                cancelWorker(workerId, future);
                return finish(bridge, new ScoutRun(workerId, task, "timeout", null,
                        System.currentTimeMillis() - start, "可写子代理超时（" + timeoutSec + "s）", null));
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                // 熔断升级（ToolLoopAbortedError）单列状态：它靠「Error 穿透 catch(Exception)」生效，
                // 但到了子代理这里被 Future.get 包成 ExecutionException——穿透机制失效。
                // 不单列的话，主模型拿到的只是「失败：工具重复调用…」文本，分不清死循环与普通失败。
                if (isLoopAborted(cause)) {
                    return finish(bridge, new ScoutRun(workerId, task, "loop_aborted", null,
                            System.currentTimeMillis() - start,
                            "子代理工具重复调用死循环，已熔断终止（" + cause.getMessage() + "）", null));
                }
                return finish(bridge, new ScoutRun(workerId, task, "failed", null,
                        System.currentTimeMillis() - start, String.valueOf(cause.getMessage()), null));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                cancelWorker(workerId, future);
                return finish(bridge, new ScoutRun(workerId, task, "failed", null,
                        System.currentTimeMillis() - start, "被中断", null));
            }
            return finish(bridge, new ScoutRun(workerId, task, "done", truncateReport(report),
                    System.currentTimeMillis() - start, null, writeArtifact(workerId, task, report)));
        } catch (RejectedExecutionException e) {
            return finish(bridge, new ScoutRun(workerId, task, "rejected", null, 0, "执行池已满", null));
        } finally {
            writableRunning.decrementAndGet();
        }
    }

    /** 可写档并发上限（db 可配，默认 3）。 */
    int writableLimit() {
        return tuningSettings.workerMaxConcurrentOrDefault();
    }

    /**
     * 原子占一个可写并发位（CAS 循环）：在途数 < limit 才占位成功。
     * 先读后加非原子——同轮并发派发会多放进一两路，突破配置上限。
     */
    private boolean acquireWritableSlot(int limit) {
        while (true) {
            int current = writableRunning.get();
            if (current >= limit) {
                return false;
            }
            if (writableRunning.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    /** 占位判定（包内可见供单测）：与派发路径同一 CAS 实现。 */
    boolean acquireWritableSlotForTest(int limit) {
        return acquireWritableSlot(limit);
    }

    /** 可写档单路超时秒（db 可配，默认 500）。 */
    int writableTimeoutSeconds() {
        return tuningSettings.workerTimeoutSecondsOrDefault();
    }

    /** 可写档在途数（包内可见供单测）。 */
    int writableRunningCount() {
        return writableRunning.get();
    }

    /**
     * 已取消的可写子代理（超时/中断/派发方放弃等待）。
     *
     * <p>为什么需要：{@code future.cancel(true)} 只置中断标志，而子代理线程多半卡在
     * LLM 流式调用或确认等待上，<b>中断打不断</b>——不设防的话，主会话已收到「超时」回执，
     * 幽灵子代理还在改文件、跑命令，最长再跑完剩余轮数。可写档是有副作用的档位，
     * 这比只读档严重一个量级。
     *
     * <p>机制：派发方放弃等待时登记 workerId；子代理工具面套 {@link WorkerStopGuard}，
     * 每次工具调用前查表，命中即抛 {@link top.dddpeter.himate.service.UserStoppedException}
     * ——沿子代理自己的 agent 循环上翻，杀死幽灵。正常完成的 worker 不登记。
     */
    private final java.util.Set<String> cancelledWorkers =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * 测试入口：注入 ShellTools（生产走 Spring 字段注入；单测直接 new 时不经过容器）。
     */
    void shellToolsForTest(top.dddpeter.himate.tools.ShellTools tools) {
        this.shellTools = tools;
    }

    /**
     * 测试入口：注入 GitTools（同 {@link #shellToolsForTest} 的缝）。
     */
    void gitToolsForTest(top.dddpeter.himate.tools.GitTools tools) {
        this.gitTools = tools;
    }

    /**
     * 熔断升级判定（与 {@code HiMateService.isRepeatLoopAborted} 同口径：类名后缀 + cause 链）。
     * 按类名匹配而非 instanceof，避免对异常类型的编译期耦合。
     */
    static boolean isLoopAborted(Throwable err) {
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
     * 派发方放弃等待时取消 worker：登记到 {@link #cancelledWorkers}（工具面守卫据此自杀）
     * 并中断其线程。中断只是辅助——真正的保险是登记表，下一次工具调用必被拦。
     */
    private void cancelWorker(String workerId, Future<?> future) {
        cancelledWorkers.add(workerId);
        future.cancel(true);
        log.warn("可写子代理已取消（幽灵拦截已布防）: workerId={}", workerId);
    }

    /** worker 是否已被派发方取消（包内可见，供工具面守卫与单测）。 */
    boolean isWorkerCancelled(String workerId) {
        return workerId != null && cancelledWorkers.contains(workerId);
    }

    /** 测试缝：模拟「派发方超时/中断后登记取消」。 */
    void cancelWorkerForTest(String workerId) {
        cancelledWorkers.add(workerId);
    }

    /**
     * 幽灵守卫的抛出点（{@link WorkerStopGuard} 每次工具调用前调）：已取消即抛
     * {@link WorkerCancelledError}，硬终止子代理自己的 agent 循环。
     * 抛出后从登记表移除——幽灵已死，不必常驻（防长会话里登记表无界增长）。
     */
    void throwIfWorkerCancelled(String workerId) {
        if (workerId != null && cancelledWorkers.remove(workerId)) {
            log.warn("幽灵子代理在工具边界自杀: workerId={}", workerId);
            throw new WorkerCancelledError(workerId);
        }
    }

    /**
     * 主会话处于只读档（ask/plan）或规划阶段（先规划后执行）时拒绝派发可写子代理。
     * 无会话上下文（sessionId=null）或相关服务缺失时放行——工具层逐次判定仍生效。
     */
    private String writableModeDenial(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        if (workStageService != null) {
            String stageDenial = workStageService.planDenial(sessionId, "派发可写子代理（改文件/跑命令）");
            if (stageDenial != null) {
                return stageDenial;
            }
        }
        if (chatModeService == null || !chatModeService.readOnly(sessionId)) {
            return null;
        }
        return chatModeService.denial(sessionId, "派发可写子代理（改文件/跑命令）");
    }

    /** 查询一路侦察的状态（scoutId 为 null 或未知时返回 null）。 */
    public ScoutRun statusOf(String scoutId) {
        return scoutId == null ? null : finished.get(scoutId);
    }

    /** 测试入口：直接走 finish 收口（不碰真实模型），验证记忆清理等副作用。 */
    void finishForTest(String scoutId) {
        finish(new ScoutRun(scoutId, "task", "done", "ok", 0, null, null));
    }

    /** 摘要截断：超 2000 字符首尾各留一半。 */
    static String truncateSummary(String summary) {
        if (summary == null) {
            return "";
        }
        if (summary.length() <= SUMMARY_MAX_CHARS) {
            return summary;
        }
        int head = SUMMARY_MAX_CHARS / 2;
        int tail = SUMMARY_MAX_CHARS - head;
        return summary.substring(0, head) + "\n…（中间已截断）\n"
                + summary.substring(summary.length() - tail);
    }

    private ScoutRun finish(ScoutRun run) {
        if (run.scoutId() != null) {
            finished.put(run.scoutId(), run);
            if (finished.size() > MAX_FINISHED) {
                finished.keySet().stream().limit(finished.size() - MAX_FINISHED).forEach(finished::remove);
            }
        }
        // 一次性子代理：产物已落盘、报告已回主 agent，记忆窗口无复用价值——
        // 不删则每次派生都留一个 memory/<scout|worker>-<uuid>.json，磁盘只增不减
        discardMemory(run.scoutId());
        log.info("子代理完成: id={} status={} duration={}ms", run.scoutId(), run.status(), run.durationMs());
        return run;
    }

    /**
     * 收尾：先发子代理终态事件（前端折叠组切到终态），再走常规收尾。
     *
     * <p>事件在常规收尾<b>之前</b>发：常规收尾会删记忆窗口，若顺序反了，
     * 终态事件发出时子代理已被判定结束，用户看不到「完成」只看到「运行中」。
     */
    private ScoutRun finish(top.dddpeter.himate.service.SubagentEventBridge bridge, ScoutRun run) {
        if (bridge != null) {
            try {
                bridge.finalEvent(run.status());
            } catch (Exception e) {
                log.warn("子代理终态事件发送失败（忽略）: id={} {}", run.scoutId(), e.getMessage());
            }
        }
        return finish(run);
    }

    /** 清理 scout 记忆（内存窗口 + 磁盘文件）；失败不影响 scout 结果。 */
    private void discardMemory(String scoutId) {
        if (scoutId == null) {
            return;
        }
        try {
            assistantRegistry.discardScoutMemory(scoutId);
        } catch (Exception e) {
            log.warn("scout 记忆清理失败: scoutId={} {}", scoutId, e.getMessage());
        }
    }

    /**
     * 构建 scout assistant：独立 AiServices 实例，只读工具面，独立轮数预算。
     * 记忆由 {@link AssistantRegistry#scoutMemoryFor} 按 scoutId 建（与主会话分目录）。
     */
    private ScoutAssistant buildAssistant(String profileId) {
        return buildAssistant(profileId, null, null);
    }
    /**
     * 构建 scout assistant：独立 AiServices 实例，只读工具面，独立轮数预算。
     *
     * <p>{@code sessionId} 非空时挂子代理过程事件桥（PLAN-SUBAGENT-VISUAL）——
     * turns 与只读工具调用转发到主会话 SSE，前端渲染成独立折叠组。
     */
    private ScoutAssistant buildAssistant(String profileId, String scoutId,
                                          top.dddpeter.himate.service.SubagentEventBridge bridge) {
        ModelProfile profile = profileId == null || profileId.isBlank()
                ? null : profileCatalog.findById(profileId);
        var builder = AiServices.builder(ScoutAssistant.class)
                .chatModel(bridge == null
                        ? modelFactory.chatModelOf(profile != null ? profile : defaultProfile())
                        : modelFactory.chatModelWith(profile != null ? profile : defaultProfile(),
                                List.of(bridge.turnListener())))
                .chatMemoryProvider(id -> assistantRegistry.scoutMemoryFor(id.toString(), profileId));
        List<Object> tools = new ArrayList<>();
        WebFetchTools webFetch = webFetchToolsProvider.getIfAvailable();
        if (webFetch != null) {
            tools.add(webFetch);
        }
        // FileTools 走白名单 ToolProvider 而非整 bean 注入：写类工具在 schema 层就不出现
        List<AiServiceTool> readonlyFiles = readonlyFileTools(bridge);
        ToolProvider readonlyFileProvider = request -> ToolProviderResult.builder()
                .addAll(readonlyFiles).build();
        builder.tools(tools.toArray())
                .toolProvider(readonlyFileProvider)
                .maxToolCallingRoundTrips(tuningSettings.roundTripsFor("scout"));
        // git 只读三件套（独立 review 的输入源）：GitTools bean 缺失时静默不挂，行为退回现状
        List<AiServiceTool> gitReadonly = gitReadonlyTools(bridge);
        if (!gitReadonly.isEmpty()) {
            builder.toolProvider(request -> ToolProviderResult.builder()
                    .addAll(gitReadonly).build());
        }
        return builder.build();
    }

    /** 从 FileTools bean 解析出只读方法（按 {@link #READONLY_FILE_TOOLS} 过滤）。 */
    List<AiServiceTool> readonlyFileTools() {
        return readonlyFileTools(null);
    }

    /** 带事件桥的重载：只读工具调用也转发到主会话 SSE（PLAN-SUBAGENT-VISUAL）。 */
    List<AiServiceTool> readonlyFileTools(top.dddpeter.himate.service.SubagentEventBridge bridge) {
        return ToolService.findTools(fileTools).stream()
                .filter(t -> READONLY_FILE_TOOLS.contains(t.name()))
                .map(t -> withForward(t, bridge))
                .toList();
    }

    /**
     * 从 GitTools bean 解析出只读三件套（按 {@link #GIT_READONLY_TOOLS} 过滤）。
     * GitTools bean 缺失时返回空列表（降级：子代理看不到 git 工具，其余照旧）。
     */
    List<AiServiceTool> gitReadonlyTools() {
        return gitReadonlyTools(null);
    }

    /** 带事件桥的重载：git 只读调用也转发到主会话 SSE。 */
    List<AiServiceTool> gitReadonlyTools(top.dddpeter.himate.service.SubagentEventBridge bridge) {
        if (gitTools == null) {
            return List.of();
        }
        return ToolService.findTools(gitTools).stream()
                .filter(t -> GIT_READONLY_TOOLS.contains(t.name()))
                .map(t -> withForward(t, bridge))
                .toList();
    }

    /**
     * 只给工具面套 SSE 转发（不加 Hook/守卫/统计——只读档无写操作，也不过主链路的策略闸）。
     */
    private AiServiceTool withForward(AiServiceTool tool,
                                      top.dddpeter.himate.service.SubagentEventBridge bridge) {
        if (bridge == null) {
            return tool;
        }
        try {
            return tool.toBuilder().toolExecutor(bridge.forward(tool.toolExecutor())).build();
        } catch (RuntimeException e) {
            log.warn("只读工具事件转发包装失败（放行）: tool={} {}", tool.name(), e.getMessage());
            return tool;
        }
    }

    /**
     * 构建可写档 assistant：独立 AiServices 实例，写工具 + 命令工具，独立轮数预算。
     *
     * <p><b>身份解耦的落点</b>：{@code chatMemoryProvider} 忽略框架传入的 id
     * （框架把它当 chatMemoryId，会传主会话 id），闭包内直接返回 workerId 对应的
     * 独立记忆窗口——于是「工具 memoryId = 主会话 id」与「记忆窗口 = 独立目录」两件事
     * 各归各位，不需要复制 FileTools/ShellTools。
     */
    private WorkerAssistant buildWritableAssistant(String profileId, String workerId,
                                                   top.dddpeter.himate.service.SubagentEventBridge bridge) {
        ModelProfile profile = profileId == null || profileId.isBlank()
                ? null : profileCatalog.findById(profileId);
        var builder = AiServices.builder(WorkerAssistant.class)
                // 带轮次监听器的模型：每轮模型输出转发出去（子代理的「turns」）
                .chatModel(bridge == null
                        ? modelFactory.chatModelOf(profile != null ? profile : defaultProfile())
                        : modelFactory.chatModelWith(profile != null ? profile : defaultProfile(),
                                List.of(bridge.turnListener())))
                // 闭包忽略入参：框架传主会话 id，这里要 worker 独立记忆窗口
                .chatMemoryProvider(id -> assistantRegistry.scoutMemoryFor(workerId, profileId));
        List<Object> tools = new ArrayList<>();
        WebFetchTools webFetch = webFetchToolsProvider.getIfAvailable();
        if (webFetch != null) {
            tools.add(webFetch);
        }
        // 写工具走白名单 ToolProvider：整 bean 注入会把 FileTools 里其余方法一并放进来。
        // 带 workerId 构建：工具面据此套幽灵守卫（派发方超时后子代理下一次工具调用即自杀）
        List<AiServiceTool> writableFiles = writableFileTools(workerId, bridge);
        ToolProvider fileProvider = request -> ToolProviderResult.builder()
                .addAll(writableFiles).build();
        builder.toolProvider(fileProvider);
        // 本地命令工具（可写档才有）：ShellTools 自身的安全门照旧生效——
        // 工具 memoryId 是主会话 id，黑名单门/危险命令人工确认/只读模式门查的都是主会话
        List<AiServiceTool> shellToolsList = writableShellTools(workerId, bridge);
        if (!shellToolsList.isEmpty()) {
            builder.toolProvider(request -> ToolProviderResult.builder()
                    .addAll(shellToolsList).build());
        }
        // git 只读三件套（自验时看自己刚改的 diff）：与只读档同一白名单与包装口径
        List<AiServiceTool> gitReadonly = gitReadonlyTools(bridge);
        if (!gitReadonly.isEmpty()) {
            builder.toolProvider(request -> ToolProviderResult.builder()
                    .addAll(gitReadonly).build());
        }
        builder.tools(tools.toArray())
                .maxToolCallingRoundTrips(tuningSettings.roundTripsFor("worker"));
        return builder.build();
    }

    /** 从 FileTools bean 解析出可写档方法（按 {@link #WRITABLE_FILE_TOOLS} 过滤）。 */
    List<AiServiceTool> writableFileTools() {
        return writableFileTools(null);
    }

    /** 带 workerId 的重载：工具面套幽灵守卫（B1）+ Hook 闸与熔断（B4）+ 统计。 */
    List<AiServiceTool> writableFileTools(String workerId) {
        return writableFileTools(workerId, null);
    }

    /** 带 workerId + 事件桥的重载：额外套 SSE 转发（PLAN-SUBAGENT-VISUAL）。 */
    List<AiServiceTool> writableFileTools(String workerId,
                                           top.dddpeter.himate.service.SubagentEventBridge bridge) {
        return ToolService.findTools(fileTools).stream()
                .filter(t -> WRITABLE_FILE_TOOLS.contains(t.name()))
                .map(t -> withGuards(t, workerId, bridge))
                .toList();
    }

    /**
     * 从 ShellTools bean 解析出可写档命令方法（按 {@link #WRITABLE_SHELL_TOOLS} 过滤）。
     * ShellTools bean 缺失时返回空列表（降级：可写档仍能改文件，只是不能跑命令）。
     */
    List<AiServiceTool> writableShellTools() {
        return writableShellTools(null);
    }

    List<AiServiceTool> writableShellTools(String workerId) {
        return writableShellTools(workerId, null);
    }

    /** 带 workerId + 事件桥的重载：额外套 SSE 转发（PLAN-SUBAGENT-VISUAL）。 */
    List<AiServiceTool> writableShellTools(String workerId,
                                            top.dddpeter.himate.service.SubagentEventBridge bridge) {
        if (shellTools == null) {
            return List.of();
        }
        return ToolService.findTools(shellTools).stream()
                .filter(t -> WRITABLE_SHELL_TOOLS.contains(t.name()))
                .map(t -> withGuards(t, workerId, bridge))
                .toList();
    }

    /**
     * 可写档工具面的统一包装（外→内）：SSE 转发 → Hook 闸 → 幽灵守卫 → 重复调用熔断 → 统计。
     *
     * <p>与主链路 {@code McpFirstToolProvider.wrapBuiltin} 同口径，少一层都留缺口：
     * <ul>
     *   <li><b>SSE 转发</b>（PLAN-SUBAGENT-VISUAL）：子代理的工具调用转发到主会话流，
     *       前端渲染成独立折叠组；无活动流时不挂（照旧只落库审计）；</li>
     *   <li><b>Hook 闸</b>（B4）：用户配的 PreToolUse 策略（如「禁止写 .env」）必须对子代理生效，
     *       否则可写档成了绕过策略闸的后门；</li>
     *   <li><b>幽灵守卫</b>（B1）：派发方超时/中断后，子代理下一次工具调用即自杀——
     *       {@code future.cancel(true)} 的中断标志打不断 LLM 流式调用，光靠它拦不住幽灵写操作；</li>
     *   <li><b>熔断</b>（B4）：子代理内同参死循环不能只靠 60 轮预算兜底（主链路是 10 次硬上限）；</li>
     *   <li><b>统计</b>：写操作必须有审计痕迹（PLAN-WRITABLE-SUBAGENT §3.7）。</li>
     * </ul>
     * 统计在熔断内层：被熔断拦截的调用不产生真实执行，不计数。
     */
    private AiServiceTool withGuards(AiServiceTool tool, String workerId,
                                      top.dddpeter.himate.service.SubagentEventBridge bridge) {
        ToolExecutor inner = withStats(tool).toolExecutor();
        inner = new ToolRepetitionGuard(inner);
        if (workerId != null) {
            inner = new WorkerStopGuard(workerId, this, inner);
        }
        inner = HookToolExecutor.over(hookService, inner);
        if (bridge != null) {
            inner = bridge.forward(inner);
        }
        try {
            return tool.toBuilder().toolExecutor(inner).build();
        } catch (RuntimeException e) {
            // 包装是旁路观测：套不上就原样放行，绝不因审计拖累写操作
            log.warn("子代理工具守卫包装失败（放行）: tool={} {}", tool.name(), e.getMessage());
            return tool;
        }
    }

    /**
     * 给工具套上调用统计（PLAN-WRITABLE-SUBAGENT §3.7）。
     *
     * <p>只读档的 scout 工具面直挂 {@code tools()}、不走 McpFirstToolProvider，
     * 因此<b>不落 tool_call_stats</b>——只读侦察无副作用，不落可接受。
     * 可写档不一样：子 agent 改文件、跑命令是<b>有副作用的写操作</b>，
     * 没有审计痕迹就无法回答「它到底改了什么、跑过什么」。
     *
     * <p>统计里的 session_id 取工具的 memoryId（= 主会话 id），因此可写子代理的写操作
     * 与主会话的写操作落在同一条会话时间线上——查「这个会话都被谁改过」时能看到。
     */
    private AiServiceTool withStats(AiServiceTool tool) {
        if (usageStatsStore == null) {
            return tool;
        }
        try {
            return tool.toBuilder()
                    .toolExecutor(new top.dddpeter.himate.config.ToolCallStatsExecutor(
                            tool.name(), null, tool.toolExecutor(), usageStatsStore))
                    .build();
        } catch (RuntimeException e) {
            // 统计是旁路观测：套不上就原样放行，绝不因审计拖累写操作
            log.warn("子代理工具统计包装失败（放行）: tool={} {}", tool.name(), e.getMessage());
            return tool;
        }
    }

    /**
     * 可写档报告截断：超 {@link #WORKER_REPORT_MAX_CHARS} 字符首尾各留一半。
     * 与只读摘要同一口径（首尾保留——错误信息通常在尾部）。
     */
    static String truncateReport(String report) {
        if (report == null) {
            return "";
        }
        if (report.length() <= WORKER_REPORT_MAX_CHARS) {
            return report;
        }
        int head = WORKER_REPORT_MAX_CHARS / 2;
        int tail = WORKER_REPORT_MAX_CHARS - head;
        return report.substring(0, head) + "\n…（中间已截断）\n"
                + report.substring(report.length() - tail);
    }

    private ModelProfile defaultProfile() {
        return assistantRegistry.defaultProfileOrNull();
    }
}
