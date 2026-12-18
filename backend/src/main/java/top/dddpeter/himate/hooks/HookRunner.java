package top.dddpeter.himate.hooks;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.runtime.SubprocessEnv;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * hook 子进程执行器（PLAN-HOOKS）：stdin 喂 payload JSON（CC 口径尾换行），
 * 收集 stdout/stderr（截断防失控），超时强杀；spawn 失败/超时一律解码为非阻断结果——
 * <b>永不抛异常</b>（hook 故障不能打断 agent 主链路）。
 *
 * <p>环境：完整用户环境 − 凭证名变量（{@link SubprocessEnv} 同 shell 工具口径）
 * + {@code CLAUDE_PROJECT_DIR}（=会话工作目录）+ {@code HIMATE_SESSION_ID}。
 * 命令串里的 {@code ${CLAUDE_PROJECT_DIR}} 占位符执行前替换（CC 口径）。
 *
 * <p>shell 选择：Linux/macOS {@code sh -c}；Windows {@code cmd /c}（CC 同款默认；
 * PowerShell 专属脚本 v2 不保证）。hook 运行在工具执行线程上，阻塞等待有硬超时上限
 * （600s）兜底，不做会话停止信号轮询——超时即强杀，用户停止的最坏代价是等到 hook 超时。
 */
@Component
public class HookRunner {

    private static final Logger log = LoggerFactory.getLogger(HookRunner.class);

    /** 单 hook 硬超时上限（秒）——无论配置写了多大都钳到这里。 */
    public static final int HARD_TIMEOUT_CAP_SECONDS = 600;
    /** 单流输出读取上限（字节）。 */
    private static final int MAX_STREAM_BYTES = 256 * 1024;

    private final SubprocessEnv subprocessEnv;

    @Autowired
    public HookRunner(SubprocessEnv subprocessEnv) {
        this.subprocessEnv = subprocessEnv;
    }

    /**
     * 执行单个事件下所有匹配 hook（串行），合并结果。groups 为空或无命中 → none（零开销路径）。
     *
     * @param eventName      官方事件名
     * @param groups         该事件的 matcher 组（来自 HookRegistry.groupsFor）
     * @param subject        matcher 匹配主体（Pre/PostToolUse=工具名，SessionStart=source，其余 null）
     * @param payloadJson    stdin payload（已含尾换行，HookEvent 组装）
     * @param sessionId      会话 id（环境变量注入；可为 null）
     * @param cwd            会话工作目录（${CLAUDE_PROJECT_DIR} 替换 + 进程目录；可为 null）
     */
    public HookProtocol.HookOutput runAll(String eventName, List<HookProtocol.MatcherGroup> groups,
                                          String subject, String payloadJson, String sessionId, Path cwd) {
        if (groups == null || groups.isEmpty()) {
            return HookProtocol.HookOutput.none();
        }
        List<HookProtocol.HookOutput> outputs = new ArrayList<>();
        for (HookProtocol.MatcherGroup group : groups) {
            if (!HookMatcher.compile(group.matcher()).test(subject)) {
                continue;
            }
            for (HookProtocol.CommandHook hook : group.hooks()) {
                outputs.add(runHook(eventName, hook, payloadJson, sessionId, cwd));
            }
        }
        return HookProtocol.merge(outputs);
    }

    /** 执行单条 command hook，解码为方言中立结果；任何异常都折叠成 none。 */
    public HookProtocol.HookOutput runHook(String eventName, HookProtocol.CommandHook hook,
                                           String payloadJson, String sessionId, Path cwd) {
        String command = hook.command();
        if (cwd != null) {
            command = command.replace("${CLAUDE_PROJECT_DIR}", cwd.toString());
        }
        int timeout = Math.min(hook.timeoutSeconds(), HARD_TIMEOUT_CAP_SECONDS);
        long started = System.currentTimeMillis();
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(shellArgv(command));
            if (cwd != null && Files.isDirectory(cwd)) {
                pb.directory(cwd.toFile());
            }
            pb.environment().clear();
            pb.environment().putAll(subprocessEnv.forShell(Map.of()));
            if (sessionId != null) {
                pb.environment().put("HIMATE_SESSION_ID", sessionId);
            }
            if (cwd != null) {
                pb.environment().put("CLAUDE_PROJECT_DIR", cwd.toString());
            }
            process = pb.start();
            // lambda 需要 effectively final 引用（ShellTools 同款）
            final Process proc = process;
            // stdin 后台写（payload 可能超过管道缓冲，进程不读 stdin 时写线程阻塞不能拖住主线程）
            String payload = payloadJson == null ? "" : payloadJson;
            CompletableFuture<Void> stdinFuture = CompletableFuture.runAsync(() -> {
                try (var out = proc.getOutputStream()) {
                    out.write(payload.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                } catch (Exception ignored) {
                    // 管道破裂不致命：脚本可能不读 stdin 就退出
                }
            });
            // stdout/stderr 并行读满/EOF（顺序读有 stderr 管道死锁风险：进程被 stderr 缓冲卡住
            // 而主线程还在等 stdout EOF——ShellTools 同款双 future 口径）
            CompletableFuture<byte[]> stdoutFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    return readCapped(proc.getInputStream());
                } catch (Exception e) {
                    return new byte[0];
                }
            });
            CompletableFuture<byte[]> stderrFuture = CompletableFuture.supplyAsync(() -> {
                try {
                    return readCapped(proc.getErrorStream());
                } catch (Exception e) {
                    return new byte[0];
                }
            });
            boolean finished = process.waitFor(timeout, TimeUnit.SECONDS);
            stdinFuture.orTimeout(5, TimeUnit.SECONDS).cancel(true);
            byte[] stdout;
            byte[] stderr;
            try {
                stdout = stdoutFuture.get(5, TimeUnit.SECONDS);
                stderr = stderrFuture.get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                stdout = new byte[0];
                stderr = new byte[0];
            }
            if (!finished) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
                log.warn("hook 超时强杀（>{}s）: event={} command={}", timeout, eventName, summary(hook.command()));
                return HookProtocol.HookOutput.none();
            }
            int exit = process.exitValue();
            HookProtocol.HookOutput result = HookCodec.decode(eventName, exit,
                    new String(stdout, StandardCharsets.UTF_8), new String(stderr, StandardCharsets.UTF_8));
            long cost = System.currentTimeMillis() - started;
            if (exit != 0 && exit != 2) {
                log.warn("hook 非阻断退出 exit={}: event={} command={} cost={}ms",
                        exit, eventName, summary(hook.command()), cost);
            } else {
                log.info("hook 执行完成: event={} exit={} rank={} cost={}ms command={}",
                        eventName, exit, HookProtocol.rankName(result.rank()), cost, summary(hook.command()));
            }
            return result;
        } catch (Exception e) {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
            // spawn 失败/读流失败/中断 = 无 exitCode 的非阻断错误，永不 throw（dsh 口径）
            log.warn("hook 执行失败（不影响主链路）: event={} command={} error={}",
                    eventName, summary(hook.command()), e.toString());
            return HookProtocol.HookOutput.none();
        }
    }

    /** Linux/macOS sh -c，Windows cmd /c（CC 默认形态）。 */
    private static String[] shellArgv(String command) {
        boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        return windows ? new String[]{"cmd", "/c", command} : new String[]{"sh", "-c", command};
    }

    /** 截断读取（防失控脚本刷爆内存）。 */
    private static byte[] readCapped(InputStream in) throws Exception {
        byte[] buf = new byte[8192];
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            int take = Math.min(n, MAX_STREAM_BYTES - total);
            if (take > 0) {
                bos.write(buf, 0, take);
                total += take;
            }
            if (total >= MAX_STREAM_BYTES) {
                break;
            }
        }
        return bos.toByteArray();
    }

    /** 日志里的命令摘要（首行截 120 字）。 */
    private static String summary(String command) {
        String s = command == null ? "" : command.replaceAll("\\s+", " ").trim();
        return s.length() <= 120 ? s : s.substring(0, 120) + "…";
    }
}
