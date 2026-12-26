package top.dddpeter.himate.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.runtime.SubprocessEnv;
import top.dddpeter.himate.service.StopSignalRegistry;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 本地命令执行工具（PLAN-V3 R5）。
 *
 * <p>三层安全门：①总闸 {@code agent.shell.allowed}/管理界面开关（关闭时调用直接拒绝）
 * ②运行模式 off/auto（SQLite 存储，可在管理界面切换）③{@link ShellGuard} 黑名单。
 * 普通命令零确认直接执行；黑名单命中的真正危险命令不再硬拒，改为人工确认
 * （批准即执行、拒绝/超时即拒，2026-12 拍板：个人代理权限开放 + 危险面留人）。
 *
 * <p>硬约束：超时钳制 {@code max-timeout-seconds}（默认 120s）且到点连同子孙进程强杀；
 * 工作目录必须落在 {@link ShellSettings} 的允许目录内（默认 {@code ~/.himate} 与用户目录，
 * 可在管理界面追加）；stdout/stderr 各截断 {@code max-output-bytes}；
 * 每次执行写 {@link ShellHistoryStore} 环形历史。
 *
 * <p>子进程环境由 {@link SubprocessEnv} 装配：完整用户环境（Windows 含注册表合并）
 * − 凭证名变量（KEY/TOKEN/SECRET/PASSWORD 子串），保证 OS 工具（node/git 等）可用。
 */
@Component
public class ShellTools {

    private static final Logger log = LoggerFactory.getLogger(ShellTools.class);

    private final ShellProperties properties;
    private final ShellGuard guard;
    /** 危险命令人工确认（黑名单命中时唯一确认面；敏感文件写确认在 FileTools 侧同款）。 */
    private final ShellConfirmService confirmService;
    private final ShellSettings settings;
    private final ShellHistoryStore history;
    private final SubprocessEnv subprocessEnv;
    /** 会话级对话模式（ask/plan 档拒绝执行命令；null=单测等无装配场景不拦）。 */
    private final top.dddpeter.himate.chat.ChatModeService chatModeService;
    /** 回合级工作阶段（PLAN-AUTO-PLAN-EXECUTE）：规划阶段拒绝执行命令；null=单测等无装配场景不拦。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private top.dddpeter.himate.chat.WorkStageService workStageService;
    /** 确认请求的监听（流式链路据此往聊天窗口推确认卡），按会话持有（对齐 FileTools 同款机制）。 */
    private final java.util.concurrent.ConcurrentHashMap<String, ConfirmNotifier> notifiers =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 确认请求登记通知：id 已入表，界面可以立即回执。 */
    @FunctionalInterface
    public interface ConfirmNotifier {
        void onRequested(String confirmId, String description, String kind);
    }

    /** shell 解析缓存（按配置值键控：配置切换自动重探；探测结果进程级缓存）。 */
    private volatile String cachedShellConfig;
    private volatile ShellLocator.ResolvedShell cachedShell;

    /**
     * 后台命令作业表（M3-2-B）：jobId → 作业状态。
     * 长命令（npm build / docker pull / uv 下载等，实测单次 30-120s）同步阻塞会让整个回合停摆，
     * 后台化后模型可先做别的事再回来取结果。上限 {@link #MAX_BACKGROUND_JOBS} 条，
     * 超出时淘汰最老的已完成作业（运行中的不淘汰）。
     */
    private final java.util.concurrent.ConcurrentHashMap<String, BackgroundJob> backgroundJobs =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int MAX_BACKGROUND_JOBS = 32;

    /** 后台作业状态：进程句柄 + 完成后的结果文本（null 表示仍在跑）。 */
    private static final class BackgroundJob {
        final String jobId;
        final String command;
        final long startedAt;
        final Process process;
        volatile String result;
        volatile boolean finished;

        BackgroundJob(String jobId, String command, long startedAt, Process process) {
            this.jobId = jobId;
            this.command = command;
            this.startedAt = startedAt;
            this.process = process;
        }
    }

    public ShellTools(ShellProperties properties,
                      ShellGuard guard,
                      ShellConfirmService confirmService,
                      ShellSettings settings,
                      ShellHistoryStore history,
                      SubprocessEnv subprocessEnv,
                      top.dddpeter.himate.chat.ChatModeService chatModeService,
                      StopSignalRegistry stopSignals) {
        StopCheck.bind(stopSignals);
        this.properties = properties;
        this.guard = guard;
        this.confirmService = confirmService;
        this.settings = settings;
        this.history = history;
        this.subprocessEnv = subprocessEnv;
        this.chatModeService = chatModeService;
    }

    /**
     * 会话处于只读档（ask/plan）或规划阶段（先规划后执行）时拒绝执行命令。命令执行是典型的「动手」，
     * 对话模式在能力面上收窄（与 HITL 审批正交）。无会话上下文（memoryId=null）放行：
     * 同步重载等内部调用不走该门。
     */
    private String chatModeDenial(String sessionId, String command) {
        if (sessionId == null) {
            return null;
        }
        String stageDenial = workStageService == null ? null : workStageService.planDenial(sessionId, "执行命令");
        if (stageDenial != null) {
            history.append(command, "readonly", -1, 0, false, "规划阶段拦截");
            return stageDenial;
        }
        if (chatModeService == null || !chatModeService.readOnly(sessionId)) {
            return null;
        }
        history.append(command, "readonly", -1, 0, false, "对话模式只读档拦截");
        return chatModeService.denial(sessionId, "执行命令");
    }

    /** 挂/摘某会话的确认通知（流式链路进 hub 前挂上，流结束摘除）；传 null 即摘除。 */
    public void setConfirmNotifier(String sessionId, ConfirmNotifier notifier) {
        if (sessionId == null) {
            return;
        }
        if (notifier == null) {
            notifiers.remove(sessionId);
        } else {
            notifiers.put(sessionId, notifier);
        }
    }

    /** 登记后推确认卡（多窗口经 hub 同步看到）；无会话或无监听时静默。 */
    private void notifyConfirm(String sessionId, String confirmId, String description, String kind) {
        if (sessionId == null) {
            return;
        }
        ConfirmNotifier n = notifiers.get(sessionId);
        if (n != null) {
            try {
                n.onRequested(confirmId, description, kind);
            } catch (Exception e) {
                log.warn("确认卡推送失败: session={} confirmId={} {}", sessionId, confirmId, e.getMessage());
            }
        }
    }

    /** 总闸是否打开（关闭时工具调用直接返回未开启提示，无需重建 assistant 缓存）。 */
    public boolean enabled() {
        return settings.enabled();
    }

    /** 默认工作目录（未指定 cwd 时使用）。 */
    public Path cwd() {
        return settings.defaultCwd();
    }

    @Tool("在本机执行一条 shell 命令并返回 exitCode/stdout/stderr。"
            + "仅在用户明确要求执行本地命令，或完成当前任务确实需要本机环境时调用；"
            + "工作目录默认是应用数据目录（会话归属项目时为项目的工作目录），可用 cwd 参数指定"
            + "（但必须落在管理界面允许的目录内，默认允许 ~/.himate、用户目录与各项目目录）；"
            + "普通命令直接执行；真正危险的命令（删除/格式化/关机等）会请求用户确认，"
            + "被拒绝或超时后不要原样重试，换一种方案；"
            + "破坏范围为根目录/整盘/家目录的命令会被直接拒绝，不存在放行通道，不要原样重试或换写法绕过。")
    public String executeCommand(@P("要执行的完整 shell 命令") String command,
                                 @P(value = "超时秒数，可省略；服务端会钳制到上限", required = false) Integer timeoutSeconds,
                                 @P(value = "工作目录（绝对路径，可省略）；必须在允许目录内", required = false) String cwd,
                                 @P(value = "输出解码编码，可省略：auto（默认，按字节自动检测 UTF-8/GBK）、UTF-8、GBK 等 charset 名；"
                                         + "命令输出中文乱码时可指定 GBK", required = false) String charsetName,
                                 @ToolMemoryId Object memoryId) {
        // 停止检查（真停止）：shell 是最长任务工具，入口与进程等待两处都拦
        StopCheck.throwIfStopped(memoryId);
        if (!settings.enabled()) {
            // 拒绝也要留痕：审计里只有命令没有结果会误读成"执行过但丢了输出"
            history.append(command, settings.mode(), -1, 0, false, "能力未开启");
            return "本地命令能力未开启（可在 设置 → 本地工具 打开开关）。";
        }
        String modeDenial = chatModeDenial(memoryId == null ? null : memoryId.toString(), command);
        if (modeDenial != null) {
            return modeDenial;
        }
        String mode = settings.mode();
        if ("off".equals(mode)) {
            history.append(command, mode, -1, 0, false, "总闸关闭");
            return "本地命令当前为关闭状态（设置 → 本地工具 可切换为「自动」）。";
        }
        String sessionId = memoryId == null ? null : memoryId.toString();
        Path workDir;
        try {
            workDir = settings.resolveCwd(cwd, sessionId);
        } catch (IllegalArgumentException e) {
            history.append(command, mode, -1, 0, false, "目录校验失败：" + e.getMessage());
            return e.getMessage();
        }
        ShellGuard.Verdict verdict = guard.check(command);
        if (!verdict.allowed()) {
            // FATAL：破坏范围不可逆，硬拒——不登记确认项、不推卡、不落审批记录
            if (!verdict.overridable() && properties.isFatalHardBlock()) {
                log.warn("不可放行的命令已拒绝: reason={} command={}", verdict.reason(), command);
                history.append(command, mode, -1, 0, false, "已拦截（不可放行）：" + verdict.reason());
                return "命令已被安全策略拒绝（" + verdict.reason() + "）：" + command
                        + "。该操作破坏范围不可逆，不提供放行通道。"
                        + "请改用范围更小的等价方案（如指定具体子目录/文件）。";
            }
            // 子代理线程里 GUARDED 不自动放行：主会话阻塞在 Task 上，用户看不到卡也无从回执；
            // 早失败让主会话接手，比静默执行安全（PLAN-SHELL-GUARD-SEVERITY §3.10 拍板 B）
            if (top.dddpeter.himate.agent.scout.WorkerAutoApprove.active()) {
                history.append(command, mode, -1, 0, false, "子代理内需确认的命令已拒绝：" + verdict.reason());
                return "该命令需要用户确认（命中：" + verdict.reason() + "），子代理不可执行。"
                        + "请回报主会话，由用户确认后执行；不要原样重试或换写法绕过。";
            }
            // GUARDED：登记确认→推卡→等人回执（个人代理拍板：权限开放，危险面留人）。
            // 无会话上下文（同步重载等内部调用）没人能回执，保留硬拒。
            if (sessionId == null) {
                log.warn("危险命令无会话上下文直接拒绝: reason={} command={}", verdict.reason(), command);
                history.append(command, mode, -1, 0, false, "已拦截：" + verdict.reason());
                return "命令已被安全策略拒绝：" + verdict.reason() + "。请换一种不涉及破坏性操作的方案。";
            }
            String description = "危险命令（命中：" + verdict.reason() + "）：" + command;
            // 归一化 grantKey：标准化命令字符串，避免别名/空格差异导致重复弹卡
            String normalizedCommand = command.trim().replaceAll("\\s+", " ");
            String grantKey = "shell:" + normalizedCommand;
            // B（2026-12-11 去死环化）：用户点过「本轮全部放行」→ 本回合后续危险命令自动放行
            //（不推卡，仍走 request+settle 落盘审计；运行前照常过停止检查）
            if (confirmService.roundAllowAll(sessionId)) {
                String autoId = confirmService.request(sessionId, command, description, "shell");
                confirmService.settle(autoId, true);
                log.info("危险命令自动放行（本轮全部放行通行证）: session={} reason={}", sessionId, verdict.reason());
                StopCheck.throwIfStopped(sessionId);
                history.append(command, mode, -1, 0, true,
                        "危险命令经「本轮全部放行」通行证执行：" + verdict.reason());
                return run(command, timeoutSeconds, mode, workDir,
                        settings.projectEnvOf(sessionId), sessionId, charsetName);
            }
            // 使用归一化 grantKey 进行会话级免重复确认
            String id = confirmService.request(sessionId, command, description, "shell", grantKey);
            notifyConfirm(sessionId, id, description, "shell");
            log.info("危险命令等待确认: id={} session={} reason={}", id, sessionId, verdict.reason());
            boolean approved = confirmService.await(id, properties.getConfirmTimeoutSeconds(), sessionId);
            if (!approved) {
                history.append(command, mode, -1, 0, false, "危险命令未确认（拒绝或超时）：" + verdict.reason());
                return "该命令命中危险规则（" + verdict.reason() + "），用户未确认执行（拒绝或超时）。"
                        + "不要原样重试，本轮内也不要再发起同一命令；"
                        + "换一种不涉及破坏性操作的方案或向用户说明并等待指示。";
            }
            // 停止后的幽灵确认卡被批准：信号仍在（未被新回合清除）时不执行，避免旧流里跑命令
            StopCheck.throwIfStopped(sessionId);
            history.append(command, mode, -1, 0, true, "危险命令经用户确认执行：" + verdict.reason());
        }
        return run(command, timeoutSeconds, mode, workDir, settings.projectEnvOf(sessionId), sessionId, charsetName);
    }

    /** 四参重载（非工具面）：无会话上下文。 */
    public String executeCommand(String command, Integer timeoutSeconds, String cwd, Object memoryId) {
        return executeCommand(command, timeoutSeconds, cwd, null, memoryId);
    }

    /** 三参重载（非工具面）：不指定工作目录与会话（用全局默认目录）。 */
    public String executeCommand(String command, Integer timeoutSeconds, String cwd) {
        return executeCommand(command, timeoutSeconds, cwd, null, null);
    }

    /** 两参重载（非工具面）：不指定工作目录与会话（用全局默认目录）。 */
    public String executeCommand(String command, Integer timeoutSeconds) {
        return executeCommand(command, timeoutSeconds, null, null, null);
    }

    // ==================== 后台命令（M3-2-B） ====================

    @Tool("在后台启动一条 shell 命令并立即返回 jobId，不阻塞当前回合。"
            + "适合耗时长的命令（前端全量 build、docker pull、包下载、远端升级等，单次 30-120 秒）；"
            + "启动后用 checkJob(jobId) 取结果。"
            + "短命令（<10 秒）直接用 executeCommand 即可，不要用本工具。"
            + "安全门与 executeCommand 完全一致（总闸/模式/黑名单/工作目录校验）。")
    public String executeCommandBackground(@P("要执行的完整 shell 命令") String command,
                                           @P(value = "超时秒数，可省略；服务端会钳制到上限", required = false) Integer timeoutSeconds,
                                           @P(value = "工作目录（绝对路径，可省略）；必须在允许目录内", required = false) String cwd,
                                           @P(value = "输出解码编码，可省略：auto（默认）、UTF-8、GBK 等 charset 名",
                                                   required = false) String charsetName,
                                           @ToolMemoryId Object memoryId) {
        StopCheck.throwIfStopped(memoryId);
        if (!settings.enabled()) {
            history.append(command, settings.mode(), -1, 0, false, "能力未开启（后台）");
            return "本地命令能力未开启（可在 设置 → 本地工具 打开开关）。";
        }
        String sessionId = memoryId == null ? null : memoryId.toString();
        String modeDenial = chatModeDenial(sessionId, command);
        if (modeDenial != null) {
            return modeDenial;
        }
        String mode = settings.mode();
        if ("off".equals(mode)) {
            history.append(command, mode, -1, 0, false, "总闸关闭（后台）");
            return "本地命令当前为关闭状态（设置 → 本地工具 可切换为「自动」）。";
        }
        Path workDir;
        try {
            workDir = settings.resolveCwd(cwd, sessionId);
        } catch (IllegalArgumentException e) {
            history.append(command, mode, -1, 0, false, "目录校验失败（后台）：" + e.getMessage());
            return e.getMessage();
        }
        // 危险命令不走后台：确认链路是同步的（推卡→等人回执），后台化会让确认卡与执行脱节。
        // FATAL 直接硬拒（不存在放行通道）；GUARDED 拒绝并引导用 executeCommand 走人工确认。
        ShellGuard.Verdict verdict = guard.check(command);
        if (!verdict.allowed()) {
            if (!verdict.overridable() && properties.isFatalHardBlock()) {
                history.append(command, mode, -1, 0, false, "已拦截（不可放行，后台）：" + verdict.reason());
                return "命令已被安全策略拒绝（" + verdict.reason() + "）：" + command
                        + "。该操作破坏范围不可逆，不提供放行通道。"
                        + "请改用范围更小的等价方案（如指定具体子目录/文件）。";
            }
            history.append(command, mode, -1, 0, false, "后台执行拒绝危险命令：" + verdict.reason());
            return "危险命令不支持后台执行（命中：" + verdict.reason()
                    + "）。请改用 executeCommand 走人工确认流程。";
        }
        try {
            ShellLocator.ResolvedShell shell = resolvedShellCached();
            ProcessBuilder pb = new ProcessBuilder(shell.argv(command))
                    .directory(workDir.toFile());
            pb.environment().clear();
            pb.environment().putAll(subprocessEnv.forShell(settings.projectEnvOf(sessionId)));
            Process process = pb.start();
            process.getOutputStream().close();

            String jobId = "job-" + Long.toHexString(System.nanoTime());
            BackgroundJob job = new BackgroundJob(jobId, command, System.currentTimeMillis(), process);
            evictOldJobsIfNeeded();
            backgroundJobs.put(jobId, job);

            int limit = effectiveLimit(timeoutSeconds);
            int cap = properties.getMaxOutputBytes();
            // 后台线程等进程结束并落结果（不阻塞调用方）
            CompletableFuture.runAsync(() -> {
                try {
                    boolean finished = waitForStoppable(process, limit, sessionId);
                    if (!finished) {
                        killTree(process);
                        process.waitFor(2, TimeUnit.SECONDS);
                    }
                    Capped out = awaitCapped(CompletableFuture.supplyAsync(
                            () -> readCapped(process.getInputStream(), cap)));
                    Capped err = awaitCapped(CompletableFuture.supplyAsync(
                            () -> readCapped(process.getErrorStream(), cap)));
                    Charset explicitCharset = resolveCharset(charsetName);
                    Charset usedCharset = explicitCharset != null
                            ? explicitCharset : detectCharset(out.bytes());
                    String outText = new String(out.bytes(), usedCharset);
                    String errText = new String(err.bytes(), usedCharset);
                    long duration = System.currentTimeMillis() - job.startedAt;
                    String summary = finished
                            ? "exit=" + process.exitValue() + " duration=" + duration + "ms"
                            : "超时（>" + limit + "s）已强杀";
                    history.append(command, mode, finished ? process.exitValue() : -1, duration,
                            out.truncated || err.truncated, summary + " | " + outText);
                    StringBuilder sb = new StringBuilder();
                    sb.append(finished ? "exitCode: " + process.exitValue()
                            : "执行超时（>" + limit + "s）已被强制终止");
                    sb.append("\ndurationMs: ").append(duration);
                    sb.append("\nshell: ").append(shell.display());
                    sb.append("\ncwd: ").append(workDir);
                    sb.append("\n--- stdout ---\n").append(outText.isBlank() ? "(空)" : outText);
                    sb.append("\n--- stderr ---\n").append(errText.isBlank() ? "(空)" : errText);
                    job.result = sb.toString();
                } catch (Exception e) {
                    String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                    job.result = "后台命令执行失败：" + msg;
                } finally {
                    job.finished = true;
                }
            });
            return "已后台启动，jobId=" + jobId + "\n命令：" + command
                    + "\n用 checkJob(jobId) 取结果（未完成会返回「仍在运行」）。";
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("后台命令启动失败: command={} error={}", command, msg);
            history.append(command, mode, -1, 0, false, "后台启动失败：" + msg);
            return "后台启动失败：" + msg;
        }
    }

    @Tool("查询后台命令（executeCommandBackground 启动）的结果。"
            + "已完成返回 exitCode/stdout/stderr；仍在运行返回「仍在运行」及已等待时长。"
            + "不要用 sleep 轮询——直接调用本工具即可，未完成时过一会儿再查。")
    public String checkJob(@P("executeCommandBackground 返回的 jobId") String jobId,
                           @ToolMemoryId Object memoryId) {
        StopCheck.throwIfStopped(memoryId);
        if (jobId == null || jobId.isBlank()) {
            return "jobId 不能为空。";
        }
        BackgroundJob job = backgroundJobs.get(jobId.trim());
        if (job == null) {
            return "找不到 jobId=" + jobId + "（可能已被淘汰或从未创建）。"
                    + "后台作业最多保留 " + MAX_BACKGROUND_JOBS + " 条。";
        }
        if (!job.finished) {
            long waited = (System.currentTimeMillis() - job.startedAt) / 1000;
            return "仍在运行（已等待 " + waited + " 秒）：" + job.command
                    + "\n稍后再调 checkJob 取结果；不要用 sleep 轮询。";
        }
        return job.result == null ? "（无结果）" : job.result;
    }

    /** 作业表超限时淘汰最老的已完成作业（运行中的不淘汰）。 */
    private void evictOldJobsIfNeeded() {
        if (backgroundJobs.size() < MAX_BACKGROUND_JOBS) {
            return;
        }
        backgroundJobs.entrySet().stream()
                .filter(e -> e.getValue().finished)
                .sorted(java.util.Comparator.comparingLong(e -> e.getValue().startedAt))
                .findFirst()
                .ifPresent(e -> backgroundJobs.remove(e.getKey()));
    }

    /**
     * 有效执行上限秒：请求参数与运行时上限取小（请求不能突破上限，上限也不能被请求抬高）。
     *
     * <p>上限来自 {@link ShellSettings#maxTimeoutSeconds()}（db 可配，yml 兜底），
     * 运行时可改，下一轮命令即生效。
     */
    int effectiveLimit(Integer timeoutSeconds) {
        int cap = effectiveMaxTimeoutSeconds();
        int requested = timeoutSeconds == null ? cap : timeoutSeconds;
        return Math.max(1, Math.min(cap, requested));
    }

    /**
     * 当前生效的单次执行上限秒（运行时值）。
     *
     * <p>外层工具预算（{@code ToolTimeoutExecutor}）必须 ≥ 本值，否则外层先把调用掐断、
     * 内层预算形同虚设——被强杀的前台进程还会继续跑成孤儿。
     */
    public int effectiveMaxTimeoutSeconds() {
        return Math.max(1, settings.maxTimeoutSeconds());
    }

    private String run(String command, Integer timeoutSeconds, String mode, Path workDir,
                       Map<String, String> extraEnv, String stopSessionId, String charsetName) {
        int limit = effectiveLimit(timeoutSeconds);
        long started = System.currentTimeMillis();
        Process process = null;
        try {
            ShellLocator.ResolvedShell shell = resolvedShellCached();
            ProcessBuilder pb = new ProcessBuilder(shell.argv(command))
                    .directory(workDir.toFile());
            pb.environment().clear();
            pb.environment().putAll(subprocessEnv.forShell(extraEnv));
            process = pb.start();
            process.getOutputStream().close();

            // lambda 需要 effectively final 引用
            final Process proc = process;
            int cap = properties.getMaxOutputBytes();
            CompletableFuture<Capped> outFuture = CompletableFuture.supplyAsync(
                    () -> readCapped(proc.getInputStream(), cap));
            CompletableFuture<Capped> errFuture = CompletableFuture.supplyAsync(
                    () -> readCapped(proc.getErrorStream(), cap));

            boolean finished = waitForStoppable(process, limit, stopSessionId);
            if (!finished) {
                killTree(proc);
                proc.waitFor(2, TimeUnit.SECONDS);
            }
            // 进程结束后补一道停止检查：等待期间用户停止 → 不再读结果，直接终止回合
            StopCheck.throwIfStopped(stopSessionId);
            Capped out = awaitCapped(outFuture);
            Capped err = awaitCapped(errFuture);
            // 输出解码（吸收自 agentscope coding/ShellCommandTool 的 charset 支持）：显式指定优先，
            // 否则按字节自动检测——中文 Windows 的 cmd/PowerShell 输出为 ANSI(GBK)，硬编码 UTF-8 会乱码；
            // stderr 沿用 stdout 的检测结果（同一进程同一编码）
            Charset explicitCharset = resolveCharset(charsetName);
            Charset usedCharset = explicitCharset != null
                    ? explicitCharset : detectCharset(out.bytes());
            String outText = new String(out.bytes(), usedCharset);
            String errText = new String(err.bytes(), usedCharset);
            String encodingLabel = explicitCharset != null
                    ? explicitCharset.name() : usedCharset.name() + " (auto)";
            long duration = System.currentTimeMillis() - started;

            String summary = finished
                    ? "exit=" + process.exitValue() + " duration=" + duration + "ms"
                    : "超时（>" + limit + "s）已强杀";
            history.append(command, mode, finished ? process.exitValue() : -1, duration,
                    out.truncated || err.truncated, summary + " | " + outText);

            StringBuilder sb = new StringBuilder();
            sb.append(finished ? "exitCode: " + process.exitValue() : "执行超时（>" + limit + "s）已被强制终止");
            sb.append("\ndurationMs: ").append(duration);
            sb.append("\nshell: ").append(shell.display());
            sb.append("\nencoding: ").append(encodingLabel);
            sb.append("\ncwd: ").append(workDir);
            if (out.truncated || err.truncated) {
                sb.append("\n注意：输出超过 ").append(properties.getMaxOutputBytes()).append(" 字节，已截断");
            }
            sb.append("\n--- stdout ---\n").append(outText.isBlank() ? "(空)" : outText);
            sb.append("\n--- stderr ---\n").append(errText.isBlank() ? "(空)" : errText);
            // 静默失败归因（2026-12-11 死循环实证）：退出码 0 但两路输出全空，模型会当成
            // 「命令成功但没输出」而反复换包装重发（同一 mvn test 换了 20+ 种写法，单轮 48 次
            // 工具调用）。真实原因多是 shell 语法不匹配——Windows 风格 cd/powershell 包装在
            // bash 下不生效。把可能性直接讲明，避免模型把外壳差异误当「换路」。
            if (finished && process.exitValue() == 0 && outText.isBlank() && errText.isBlank()) {
                sb.append("\n\n【空输出提示】退出码 0 但 stdout/stderr 均为空——多数是命令没有真正执行，"
                        + "而不是「执行成功且无输出」。当前 shell 是 ").append(shell.display())
                        .append("：Windows 风格路径（cd D:\\...）与 powershell -Command 包装在这里常不生效；"
                                + "请改用当前 shell 的语法（如 cd /d/... && 命令）或换工具核实，"
                                + "不要换引号/包装样式原样重发。若命令本就静默成功"
                                + "（git add、mkdir、cp 等），视为已完成，不必再核实。");
            } else if (!finished) {
                // 超时同样要讲清楚：换包装/换引号重试同一条慢命令大概率仍超时，得缩范围或提超时
                sb.append("\n\n【超时提示】命令超时被强杀，已产生的结果可能不完整。换引号或换包装"
                        + "重试同一条命令通常仍会超时：请先缩小执行范围（如只跑失败用例）、"
                        + "提高 timeoutSeconds，或改用更轻量的验证方式。");
            }
            return sb.toString();
        } catch (top.dddpeter.himate.service.UserStoppedException stop) {
            // 评审 P1-3：停止自杀必须继续上翻——广捕 catch 会把它降级成普通错误文本，
            // agent 循环杀不死、锁要到超时才释放；特定 catch 前置放行（不受检，无需 throws）。
            // 上翻前强杀进程树：waitForStoppable 循环内直接抛出，下方 killTree 不可达，
            // 不补杀则子进程成孤儿（批准后的危险命令启动即被抛奍，破坏性操作继续跑）
            if (process != null && process.isAlive()) {
                killTree(process);
            }
            throw stop;
        } catch (Exception e) {
            if (process != null && process.isAlive()) {
                // 杀整棵树而非只杀父进程：Windows 上 cmd.exe 被杀后子进程（Maven 等）会继续持管道，
                // 表现为「工具调用已被掐断，但脱离的 Maven 还在跑」——孤儿进程仍在消耗 CPU/IO。
                killTree(process);
            }
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("本地命令执行失败: command={} error={}", command, msg);
            history.append(command, mode, -1, System.currentTimeMillis() - started, false, "执行失败：" + msg);
            return "执行失败：" + msg;
        }
    }

    /** 子进程被强杀后，管道可能被子进程的子进程继续持有：限时读取，拿不到就返回空。 */
    private static Capped awaitCapped(CompletableFuture<Capped> future) {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            return new Capped(new byte[0], false);
        }
    }

    /** 轮询等待子进程结束，步进内检查停止信号（评审 P1-3）：单挡 waitFor 会占锁到命令
     * 自然结束，长命令运行中停止无效。命中停止返回 false（调用方 killTree 后由既有
     * StopCheck.throwIfStopped 统一抛自杀），自然结束返回 true，超时也返回 false。 */
    private static boolean waitForStoppable(Process process, int limitSeconds, String stopSessionId)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + limitSeconds * 1000L;
        while (true) {
            StopCheck.throwIfStopped(stopSessionId);
            if (process.waitFor(500, TimeUnit.MILLISECONDS)) {
                return true;
            }
            if (System.currentTimeMillis() >= deadline) {
                return false;
            }
        }
    }

    /** 连同子孙进程一起强杀（Windows 上 cmd.exe 被杀后子进程会继续持管道）。 */
    private static void killTree(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    /** 读取最多 cap 字节；超出部分继续读掉（防止子进程因管道满而阻塞）并标记截断。
     * 解码在读取完成后统一做（编码可能要自动检测，见 {@link #detectCharset}）。 */
    static Capped readCapped(InputStream in, int cap) {
        try (in) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream(Math.min(cap, 64 * 1024));
            byte[] chunk = new byte[8192];
            boolean truncated = false;
            int n;
            while ((n = in.read(chunk)) > 0) {
                int room = cap - buf.size();
                if (room > 0) {
                    buf.write(chunk, 0, Math.min(room, n));
                }
                if (n > room) {
                    truncated = true;
                }
            }
            return new Capped(buf.toByteArray(), truncated);
        } catch (Exception e) {
            return new Capped(new byte[0], false);
        }
    }

    record Capped(byte[] bytes, boolean truncated) {
    }

    // ==================== 输出编码（吸收自 agentscope coding/ShellCommandTool） ====================

    /** 解析编码配置/参数：auto 或空白 → null（自动检测）；非法名回退自动检测并告警。 */
    private Charset resolveCharset(String charsetName) {
        String effective = (charsetName == null || charsetName.isBlank())
                ? properties.getEncoding() : charsetName;
        if (effective == null || effective.isBlank() || "auto".equalsIgnoreCase(effective.trim())) {
            return null;
        }
        try {
            return Charset.forName(effective.trim());
        } catch (Exception e) {
            log.warn("无效的输出编码 '{}'，回退自动检测", effective);
            return null;
        }
    }

    private static final Charset GBK_CHARSET = Charset.forName("GBK");

    /**
     * 自动检测输出编码：UTF-8 严格解码零误差即 UTF-8（含纯 ASCII）；否则与 GBK 各打分取更优。
     * 中文 Windows 的 cmd/PowerShell 默认输出 ANSI(GBK)，Git Bash 恒为 UTF-8；
     * 纯 ASCII 两种编码下相同，恒判 UTF-8。
     */
    static Charset detectCharset(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return StandardCharsets.UTF_8;
        }
        long utf8 = decodeScore(bytes, StandardCharsets.UTF_8);
        if (utf8 == 0) {
            return StandardCharsets.UTF_8;
        }
        long gbk = decodeScore(bytes, GBK_CHARSET);
        return gbk < utf8 ? GBK_CHARSET : StandardCharsets.UTF_8;
    }

    /**
     * 解码质量分（越小越好）：UTF-8 对合法序列几乎不出错，GBK 中文序列绝大多数不是合法 UTF-8，
     * 「严格解码失败」即强信号；GBK 覆盖广、光靠失败判不出来，异常控制字符罚分补上区分度。
     */
    private static long decodeScore(byte[] bytes, Charset cs) {
        CharsetDecoder decoder = cs.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        CharBuffer cb;
        try {
            cb = decoder.decode(ByteBuffer.wrap(bytes));
        } catch (CharacterCodingException e) {
            return Long.MAX_VALUE / 2;
        }
        long penalty = 0;
        for (int i = 0; i < cb.length(); i++) {
            char c = cb.get(i);
            if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') {
                penalty++;
            }
        }
        return penalty;
    }

    /** 平台 shell（经 {@link ShellLocator}）：Windows 按配置选 auto（bash→PowerShell→cmd 探测）/关键字/自定义路径，其他平台恒用 sh。 */
    private String[] shellCommand(String command) {
        return resolvedShellCached().argv(command);
    }

    /** 当前实际使用的 shell 展示名（设置界面「当前实际使用」；含降级后的结果）。 */
    public String resolvedShell() {
        return resolvedShellCached().display();
    }

    /** 当前实际使用的 shell 种类（sh/bash/powershell/cmd；安全命令白名单按家族选表）。 */
    public String resolvedShellKind() {
        return resolvedShellCached().kind();
    }

    /** 解析并缓存：探测 PATH 取子进程将看到的合并 PATH（与实际执行环境一致）。 */
    private ShellLocator.ResolvedShell resolvedShellCached() {
        String config = settings == null ? "auto" : settings.shell();
        ShellLocator.ResolvedShell cached = cachedShell;
        if (cached != null && config.equals(cachedShellConfig)) {
            return cached;
        }
        ShellLocator.ResolvedShell resolved = ShellLocator.resolve(config,
                ShellLocator.realEnv(subprocessEnv.mergedPath()));
        this.cachedShellConfig = config;
        this.cachedShell = resolved;
        return resolved;
    }
}
