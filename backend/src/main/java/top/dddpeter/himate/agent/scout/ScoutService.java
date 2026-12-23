package top.dddpeter.himate.agent.scout;

import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.tool.AiServiceTool;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderResult;
import dev.langchain4j.service.tool.ToolService;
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
    /** 摘要字符上限：超限首尾保留（错误信息通常在尾部，与前端 truncateToolOutput 口径一致）。 */
    static final int SUMMARY_MAX_CHARS = 2000;
    /** 默认并发上限（执行池大小）。 */
    static final int DEFAULT_MAX_CONCURRENT = 4;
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
        Path file = dir.resolve("scout-" + stamp + "-" + scoutId.substring(MEMORY_ID_PREFIX.length()) + ".md");
        String body = "# Scout 侦察原文\n\n- 时间：" + LocalDateTime.now()
                + "\n- scoutId：" + scoutId + "\n\n## 任务\n\n" + task + "\n\n## 结果\n\n" + summary + "\n";
        try {
            Files.writeString(file, body, StandardCharsets.UTF_8);
            return file.toString();
        } catch (IOException e) {
            log.warn("scout 产物落盘失败: {}", file, e);
            return null;
        }
    }

    /** 在途并发计数。 */
    private final AtomicInteger running = new AtomicInteger();
    /** 已完成的最近记录（供 status 查询；容量有界）。 */
    private final Map<String, ScoutRun> finished = new ConcurrentHashMap<>();
    /** 执行池：daemon 线程，应用退出即消亡。 */
    private final ExecutorService pool = Executors.newFixedThreadPool(DEFAULT_MAX_CONCURRENT, r -> {
        Thread t = new Thread(r, "scout-worker");
        t.setDaemon(true);
        return t;
    });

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
        int limit = tuningSettings.scoutMaxConcurrentOrDefault();
        if (!admit(limit)) {
            return new ScoutRun(null, task, "rejected", null, 0,
                    "侦察并发已达上限 " + limit + "，请等待在途侦察完成或合并任务后再派生", null);
        }
        String scoutId = MEMORY_ID_PREFIX + UUID.randomUUID();
        running.incrementAndGet();
        long start = System.currentTimeMillis();
        try {
            ScoutAssistant assistant = buildAssistant(profileId);
            Callable<String> call = () -> assistant.scout(scoutId, task);
            Future<String> future = pool.submit(call);
            int timeoutSec = tuningSettings.scoutTimeoutSecondsOrDefault();
            String summary;
            try {
                summary = future.get(timeoutSec, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                future.cancel(true);
                return finish(new ScoutRun(scoutId, task, "timeout", null,
                        System.currentTimeMillis() - start, "侦察超时（" + timeoutSec + "s）", null));
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                return finish(new ScoutRun(scoutId, task, "failed", null,
                        System.currentTimeMillis() - start, String.valueOf(cause.getMessage()), null));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                future.cancel(true);
                return finish(new ScoutRun(scoutId, task, "failed", null,
                        System.currentTimeMillis() - start, "被中断", null));
            }
            return finish(new ScoutRun(scoutId, task, "done", truncateSummary(summary),
                    System.currentTimeMillis() - start, null, writeArtifact(scoutId, task, summary)));
        } catch (RejectedExecutionException e) {
            return finish(new ScoutRun(scoutId, task, "rejected", null, 0, "执行池已满", null));
        } finally {
            running.decrementAndGet();
        }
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
        // 一次性侦察：产物已落盘、摘要已回主 agent，记忆窗口无复用价值——
        // 不删则每次派生都留一个 memory/scout-<uuid>.json，磁盘只增不减
        discardMemory(run.scoutId());
        log.info("scout 完成: id={} status={} duration={}ms", run.scoutId(), run.status(), run.durationMs());
        return run;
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
        ModelProfile profile = profileId == null || profileId.isBlank()
                ? null : profileCatalog.findById(profileId);
        var builder = AiServices.builder(ScoutAssistant.class)
                .chatModel(modelFactory.chatModelOf(profile != null ? profile : defaultProfile()))
                .chatMemoryProvider(id -> assistantRegistry.scoutMemoryFor(id.toString(), profileId));
        List<Object> tools = new ArrayList<>();
        WebFetchTools webFetch = webFetchToolsProvider.getIfAvailable();
        if (webFetch != null) {
            tools.add(webFetch);
        }
        // FileTools 走白名单 ToolProvider 而非整 bean 注入：写类工具在 schema 层就不出现
        List<AiServiceTool> readonlyFiles = readonlyFileTools();
        ToolProvider readonlyFileProvider = request -> ToolProviderResult.builder()
                .addAll(readonlyFiles).build();
        builder.tools(tools.toArray())
                .toolProvider(readonlyFileProvider)
                .maxToolCallingRoundTrips(tuningSettings.roundTripsFor("scout"));
        return builder.build();
    }

    /** 从 FileTools bean 解析出只读方法（按 {@link #READONLY_FILE_TOOLS} 过滤）。 */
    List<AiServiceTool> readonlyFileTools() {
        return ToolService.findTools(fileTools).stream()
                .filter(t -> READONLY_FILE_TOOLS.contains(t.name()))
                .toList();
    }

    private ModelProfile defaultProfile() {
        return assistantRegistry.defaultProfileOrNull();
    }
}
