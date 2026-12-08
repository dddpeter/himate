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
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 本地命令执行工具（PLAN-V3 R5）。
 *
 * <p>三层安全门：①总闸 {@code agent.shell.allowed}/管理界面开关（关闭时调用直接拒绝）
 * ②运行模式 off/confirm/auto（SQLite 存储，可在管理界面切换）③{@link ShellGuard} 黑名单。
 * confirm 模式下 {@link ShellSafeList} 白名单命中的纯只读命令免人工确认（黑名单仍前置拦截）。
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
    private final ShellConfirmService confirmService;
    private final ShellSettings settings;
    private final ShellHistoryStore history;
    private final SubprocessEnv subprocessEnv;
    /** 会话级对话模式（ask/plan 档拒绝执行命令；null=单测等无装配场景不拦）。 */
    private final top.dddpeter.himate.chat.ChatModeService chatModeService;
    /** 会话级 HITL 策略（allow_all/allow_tools 白名单跳过确认；null=单测等无装配场景不生效）。 */
    private final HitlPolicyService hitlPolicyService;
    /** 安全命令白名单（confirm 模式下纯只读命令免确认；null=单测等无装配场景不生效）。 */
    private final ShellSafeList safeList;
    /** 确认请求的监听（流式链路据此往聊天窗口推确认卡），按会话持有（对齐 FileTools 同款机制）。 */
    private final java.util.concurrent.ConcurrentHashMap<String, ConfirmNotifier> notifiers =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** shell 解析缓存（按配置值键控：配置切换自动重探；探测结果进程级缓存）。 */
    private volatile String cachedShellConfig;
    private volatile ShellLocator.ResolvedShell cachedShell;

    /** 确认请求登记通知：id 已入表，界面可以立即回执。 */
    @FunctionalInterface
    public interface ConfirmNotifier {
        void onRequested(String confirmId, String description, String kind);
    }

    public ShellTools(ShellProperties properties,
                      ShellGuard guard,
                      ShellConfirmService confirmService,
                      ShellSettings settings,
                      ShellHistoryStore history,
                      SubprocessEnv subprocessEnv,
                      top.dddpeter.himate.chat.ChatModeService chatModeService,
                      HitlPolicyService hitlPolicyService,
                      ShellSafeList safeList,
                      StopSignalRegistry stopSignals) {
        StopCheck.bind(stopSignals);
        this.properties = properties;
        this.guard = guard;
        this.confirmService = confirmService;
        this.settings = settings;
        this.history = history;
        this.subprocessEnv = subprocessEnv;
        this.chatModeService = chatModeService;
        this.hitlPolicyService = hitlPolicyService;
        this.safeList = safeList;
    }

    /**
     * 会话处于只读档（ask/plan）时拒绝执行命令。命令执行是典型的「动手」，
     * 对话模式在能力面上收窄（与 HITL 审批正交）。无会话上下文（memoryId=null）放行：
     * 同步重载等内部调用不走该门。
     */
    private String chatModeDenial(String sessionId, String command) {
        if (sessionId == null || chatModeService == null || !chatModeService.readOnly(sessionId)) {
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
            + "危险命令（删除/格式化/关机等）会被拒绝。"
            + "confirm 模式下会请求用户确认，被拒绝时不要重试同一命令，改换其他方案。")
    public String executeCommand(@P("要执行的完整 shell 命令") String command,
                                 @P(value = "超时秒数，可省略；服务端会钳制到上限", required = false) Integer timeoutSeconds,
                                 @P(value = "工作目录（绝对路径，可省略）；必须在允许目录内", required = false) String cwd,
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
            return "本地命令当前为关闭状态（设置 → 本地工具 可切换为「需确认」或「自动」）。";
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
            log.warn("本地命令被黑名单拦截: reason={} command={}", verdict.reason(), command);
            history.append(command, mode, -1, 0, false, "已拦截：" + verdict.reason());
            return "命令已被安全策略拒绝：" + verdict.reason() + "。请换一种不涉及破坏性操作的方案。";
        }
        if ("confirm".equals(mode)) {
            // 会话级 HITL 覆盖（PLAN-CAPABILITY-UPGRADES 五）：allow_all / 白名单命中跳过确认。
            // 只在此处生效——ShellGuard 黑名单（上方）与敏感文件写确认（FileTools）永不 bypass；
            // 历史留痕 bypass 语义，审计可回查
            boolean hitlBypass = hitlPolicyService != null && hitlPolicyService.bypass(sessionId, "executeCommand");
            if (hitlBypass) {
                history.append(command, mode, -1, 0, true, "会话 HITL 档位放行（"
                        + hitlPolicyService.policyOf(sessionId).mode() + "）");
            } else if (safeList != null && safeList.isSafe(command, resolvedShellCached().kind())) {
                // 安全命令白名单：纯只读诊断命令免确认（黑名单已在其上方判定，绕不过；审计留痕）
                history.append(command, mode, -1, 0, true, "安全命令白名单放行");
                log.info("本地命令白名单放行: command={}", command);
            } else {
            // 带会话登记：审批写活跃回合（审计）；同时推确认卡到聊天窗口（此前只有管理界面能确认）
            // 登记即通知（先推卡后等待）：先 await 再推卡会白丢时间——确认项可能在卡片出现前
            // 就被管理界面或别处处理掉，聊天窗口就再也等不到这张卡
            String id = confirmService.request(sessionId, command, null, "shell");
            notifyConfirm(sessionId, id, command, "shell");
            log.info("本地命令等待确认: id={} session={}", id, sessionId);
            boolean approved = confirmService.await(id, properties.getConfirmTimeoutSeconds());
            if (!approved) {
                history.append(command, mode, -1, 0, false, "用户未确认（拒绝或超时）");
                return "用户未确认执行该命令（拒绝或超时），不要重试同一命令，请改用其他方式或询问用户。";
            }
            }
        }
        return run(command, timeoutSeconds, mode, workDir, settings.projectEnvOf(sessionId), sessionId);
    }

    /** 三参重载（非工具面）：不指定工作目录与会话（用全局默认目录）。 */
    public String executeCommand(String command, Integer timeoutSeconds, String cwd) {
        return executeCommand(command, timeoutSeconds, cwd, null);
    }

    /** 两参重载（非工具面）：不指定工作目录与会话（用全局默认目录）。 */
    public String executeCommand(String command, Integer timeoutSeconds) {
        return executeCommand(command, timeoutSeconds, null, null);
    }

    private String run(String command, Integer timeoutSeconds, String mode, Path workDir,
                       Map<String, String> extraEnv, String stopSessionId) {
        int limit = Math.max(1, Math.min(properties.getMaxTimeoutSeconds(),
                timeoutSeconds == null ? properties.getMaxTimeoutSeconds() : timeoutSeconds));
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
            long duration = System.currentTimeMillis() - started;

            String summary = finished
                    ? "exit=" + process.exitValue() + " duration=" + duration + "ms"
                    : "超时（>" + limit + "s）已强杀";
            history.append(command, mode, finished ? process.exitValue() : -1, duration,
                    out.truncated || err.truncated, summary + " | " + out.text);

            StringBuilder sb = new StringBuilder();
            sb.append(finished ? "exitCode: " + process.exitValue() : "执行超时（>" + limit + "s）已被强制终止");
            sb.append("\ndurationMs: ").append(duration);
            sb.append("\nshell: ").append(shell.display());
            sb.append("\ncwd: ").append(workDir);
            if (out.truncated || err.truncated) {
                sb.append("\n注意：输出超过 ").append(properties.getMaxOutputBytes()).append(" 字节，已截断");
            }
            sb.append("\n--- stdout ---\n").append(out.text.isBlank() ? "(空)" : out.text);
            sb.append("\n--- stderr ---\n").append(err.text.isBlank() ? "(空)" : err.text);
            return sb.toString();
        } catch (top.dddpeter.himate.service.UserStoppedException stop) {
            // 评审 P1-3：停止自杀必须继续上翻——广捕 catch 会把它降级成普通错误文本，
            // agent 循环杀不死、锁要到超时才释放；特定 catch 前置放行（不受检，无需 throws）
            throw stop;
        } catch (Exception e) {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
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
            return new Capped("", false);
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

    /** 读取最多 cap 字节；超出部分继续读掉（防止子进程因管道满而阻塞）并标记截断。 */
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
            return new Capped(buf.toString(StandardCharsets.UTF_8), truncated);
        } catch (Exception e) {
            return new Capped("", false);
        }
    }

    record Capped(String text, boolean truncated) {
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
