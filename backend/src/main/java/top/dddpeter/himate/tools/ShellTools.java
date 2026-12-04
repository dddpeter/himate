package top.dddpeter.himate.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 本地命令执行工具（PLAN-V3 R5）。
 *
 * <p>三层安全门：①{@code agent.shell.allowed} 总闸（关闭时本 Bean 不注册，模型看不到）
 * ②运行模式 off/confirm/auto（SQLite 存储，可在管理界面切换）③{@link ShellGuard} 黑名单。
 *
 * <p>硬约束：超时钳制 {@code max-timeout-seconds}（默认 120s）且到点强杀；
 * 工作目录锁死在 storage.local-path（不可由模型指定）；stdout/stderr 各截断
 * {@code max-output-bytes}；每次执行写 {@link ShellHistoryStore} 环形历史。
 */
@Component
public class ShellTools {

    private static final Logger log = LoggerFactory.getLogger(ShellTools.class);

    private final ShellProperties properties;
    private final ShellGuard guard;
    private final ShellConfirmService confirmService;
    private final ShellModeStore modeStore;
    private final ShellHistoryStore history;
    private final Path cwd;

    public ShellTools(ShellProperties properties,
                      ShellGuard guard,
                      ShellConfirmService confirmService,
                      ShellModeStore modeStore,
                      ShellHistoryStore history,
                      org.springframework.core.env.Environment env) {
        this.properties = properties;
        this.guard = guard;
        this.confirmService = confirmService;
        this.modeStore = modeStore;
        this.history = history;
        this.cwd = resolveCwd(properties, env);
    }

    /** 总闸是否打开（关闭时 AssistantRegistry 不注册本工具，模型不可见）。 */
    public boolean enabled() {
        return properties.isAllowed();
    }

    /** 实际工作目录（工作目录锁死的落点）。 */
    public Path cwd() {
        return cwd;
    }

    @Tool("在本机执行一条 shell 命令并返回 exitCode/stdout/stderr。"
            + "仅在用户明确要求执行本地命令，或完成当前任务确实需要本机环境时调用；"
            + "命令会在固定工作目录下执行，工作目录不可指定，危险命令（删除/格式化/关机等）会被拒绝。"
            + "confirm 模式下会请求用户确认，被拒绝时不要重试同一命令，改换其他方案。")
    public String executeCommand(@P("要执行的完整 shell 命令") String command,
                                 @P("超时秒数，可省略；服务端会钳制到上限") Integer timeoutSeconds) {
        if (!properties.isAllowed()) {
            return "本地命令能力未开启（agent.shell.allowed=false）。";
        }
        String mode = modeStore.mode();
        if ("off".equals(mode)) {
            return "本地命令当前为关闭状态（设置 → 本地工具 可切换为「需确认」或「自动」）。";
        }
        ShellGuard.Verdict verdict = guard.check(command);
        if (!verdict.allowed()) {
            log.warn("本地命令被黑名单拦截: reason={} command={}", verdict.reason(), command);
            history.append(command, mode, -1, 0, false, "已拦截：" + verdict.reason());
            return "命令已被安全策略拒绝：" + verdict.reason() + "。请换一种不涉及破坏性操作的方案。";
        }
        if ("confirm".equals(mode)) {
            String id = confirmService.request(command);
            boolean approved = confirmService.await(id, properties.getConfirmTimeoutSeconds());
            if (!approved) {
                history.append(command, mode, -1, 0, false, "用户未确认（拒绝或超时）");
                return "用户未确认执行该命令（拒绝或超时），不要重试同一命令，请改用其他方式或询问用户。";
            }
        }
        return run(command, timeoutSeconds, mode);
    }

    private String run(String command, Integer timeoutSeconds, String mode) {
        int limit = Math.max(1, Math.min(properties.getMaxTimeoutSeconds(),
                timeoutSeconds == null ? properties.getMaxTimeoutSeconds() : timeoutSeconds));
        long started = System.currentTimeMillis();
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(shellCommand(command))
                    .directory(cwd.toFile());
            process = pb.start();
            process.getOutputStream().close();

            // lambda 需要 effectively final 引用
            final Process proc = process;
            int cap = properties.getMaxOutputBytes();
            CompletableFuture<Capped> outFuture = CompletableFuture.supplyAsync(
                    () -> readCapped(proc.getInputStream(), cap));
            CompletableFuture<Capped> errFuture = CompletableFuture.supplyAsync(
                    () -> readCapped(proc.getErrorStream(), cap));

            boolean finished = process.waitFor(limit, TimeUnit.SECONDS);
            if (!finished) {
                killTree(proc);
                proc.waitFor(2, TimeUnit.SECONDS);
            }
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
            if (out.truncated || err.truncated) {
                sb.append("\n注意：输出超过 ").append(properties.getMaxOutputBytes()).append(" 字节，已截断");
            }
            sb.append("\n--- stdout ---\n").append(out.text.isBlank() ? "(空)" : out.text);
            sb.append("\n--- stderr ---\n").append(err.text.isBlank() ? "(空)" : err.text);
            return sb.toString();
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

    /** 平台 shell：Windows 用 cmd /c，其他用 sh -c。 */
    private static String[] shellCommand(String command) {
        String os = System.getProperty("os.name", "").toLowerCase();
        return os.contains("win")
                ? new String[]{"cmd.exe", "/c", command}
                : new String[]{"sh", "-c", command};
    }

    /** 工作目录锁死：优先 agent.shell.cwd，其次 storage.local-path；不存在则用当前目录。 */
    private static Path resolveCwd(ShellProperties properties, org.springframework.core.env.Environment env) {
        String raw = properties.getCwd();
        if (raw == null || raw.isBlank()) {
            raw = env.getProperty("storage.local-path", "");
        }
        String home = System.getProperty("user.home");
        if (raw != null && !raw.isBlank()) {
            String expanded = raw.startsWith("~") ? home + raw.substring(1) : raw;
            Path p = Path.of(expanded);
            try {
                Files.createDirectories(p);
                return p.toAbsolutePath().normalize();
            } catch (Exception e) {
                log.warn("本地命令工作目录创建失败，回退用户目录: {}", e.getMessage());
            }
        }
        return Path.of(home).toAbsolutePath().normalize();
    }
}
