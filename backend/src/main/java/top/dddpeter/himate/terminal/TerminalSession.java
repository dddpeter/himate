package top.dddpeter.himate.terminal;

import com.pty4j.PtyProcess;
import com.pty4j.PtyProcessBuilder;
import com.pty4j.WinSize;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * 单个终端会话：一条 WS 连接对应一个 PTY 子 shell（PLAN-TERMINAL）。
 *
 * <p>生命周期：{@code start()} 拉起 PTY 并开读线程 → 前端输入经 {@code write()} 进
 * PTY stdin → 输出经 {@code onData} 回调（UTF-8 增量解码，跨包截断的多字节序列不会
 * 变成乱码）→ 进程退出后 {@code onExit} 回调并释放。WS 断开即 {@code destroy()}，
 * 不留孤儿 shell。
 *
 * <p>线程模型：pty4j 的 {@code getInputStream()} 是阻塞读，必须用专用线程
 * {@code waitFor}/{@code read}，不能占容器线程池。
 */
public class TerminalSession {

    private static final Logger log = LoggerFactory.getLogger(TerminalSession.class);

    /** 输出回调：参数为已按 UTF-8 解码的增量文本。 */
    public interface DataListener {
        void onData(String text);
    }

    /** 退出回调：参数为 shell 退出码。 */
    public interface ExitListener {
        void onExit(int exitCode);
    }

    private final PtyProcess process;
    private final OutputStream stdin;
    private final InputStream stdout;
    private final Thread readerThread;
    private final Thread watchThread;
    private volatile boolean closed;

    private TerminalSession(PtyProcess process, DataListener onData, ExitListener onExit) throws IOException {
        this.process = process;
        this.stdin = process.getOutputStream();
        this.stdout = process.getInputStream();
        Utf8Assembler assembler = new Utf8Assembler();
        this.readerThread = new Thread(() -> {
            byte[] buf = new byte[8192];
            try {
                int n;
                while ((n = stdout.read(buf)) > 0) {
                    onData.onData(assembler.decode(buf, n));
                }
            } catch (IOException e) {
                if (!closed) {
                    log.debug("终端输出读取中断（PTY 关闭）: {}", e.getMessage());
                }
            }
            onExit.onExit(0);
        }, "terminal-reader");
        this.readerThread.setDaemon(true);
        this.watchThread = new Thread(() -> {
            int code = -1;
            try {
                code = process.waitFor();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            onExit.onExit(code);
        }, "terminal-watch");
        this.watchThread.setDaemon(true);
    }

    /**
     * 拉起 PTY 子 shell。
     *
     * @param cols        初始列数（xterm 面板宽度换算）
     * @param rows        初始行数
     * @param shellConfig shell 配置（{@code ShellSettings.shell()} 口径：auto/bash/
     *                    powershell/cmd 或可执行文件路径），auto 走平台探测
     * @param cwd         初始工作目录（调用方保证存在且是目录）
     * @param onData      输出回调（读线程调用，注意线程安全）
     * @param onExit      退出回调（watch 线程调用；进程被 destroy 时也会触发一次）
     */
    public static TerminalSession spawn(int cols, int rows, String shellConfig, String cwd,
                                        DataListener onData, ExitListener onExit) throws IOException {
        String shell = resolveShellCommand(shellConfig);
        Map<String, String> env = new HashMap<>(System.getenv());
        // TERM/COLORTERM 不设会导致 vim/htop 无色、退格与清屏失效；LANG 保证中文输出编码
        env.putIfAbsent("TERM", "xterm-256color");
        env.putIfAbsent("COLORTERM", "truecolor");
        PtyProcess process = new PtyProcessBuilder(new String[]{shell})
                .setEnvironment(env)
                .setDirectory(cwd)
                .setInitialColumns(cols)
                .setInitialRows(rows)
                .setRedirectErrorStream(true)
                .start();
        TerminalSession session = new TerminalSession(process, onData, onExit);
        session.readerThread.start();
        session.watchThread.start();
        log.info("终端会话启动: shell={} cwd={} cols={} rows={}", shell, cwd, cols, rows);
        return session;
    }

    /** 前端键盘输入写入 PTY stdin（PTY 在 raw 模式，换行必须是 \r）。 */
    public void write(String data) throws IOException {
        stdin.write(data.getBytes(StandardCharsets.UTF_8));
        stdin.flush();
    }

    /** 前端面板尺寸变化同步到 PTY（TIOCSWINSZ / ConPTY resize）。 */
    public void resize(int cols, int rows) {
        process.setWinSize(new WinSize(cols, rows));
    }

    /** 关闭会话：杀子进程 + 中断阻塞读。幂等，WS 断开与后端停机共用。 */
    public void destroy() {
        if (closed) {
            return;
        }
        closed = true;
        process.destroy();
        readerThread.interrupt();
        watchThread.interrupt();
    }

    /**
     * shell 配置解析（拍板 D4：沿用 ShellSettings.shell() 口径）。auto 走平台探测
     * （Windows pwsh→powershell.exe，unix $SHELL→/bin/bash）；bash/powershell/cmd
     * 关键字映射到对应可执行；其余视为自定义可执行文件路径原样透传（启动失败由
     * handler 回「终端进程启动失败」，与 ShellTools 的降级链不同——终端没有降级面）。
     */
    static String resolveShellCommand(String shellConfig) {
        String v = (shellConfig == null || shellConfig.isBlank()) ? "auto" : shellConfig.trim();
        switch (v.toLowerCase()) {
            case "auto":
                return detectShell();
            case "bash":
                return "bash";
            case "powershell":
                return "powershell.exe";
            case "cmd":
                return "cmd.exe";
            default:
                return v; // 自定义可执行路径（ShellSettings.setShell 已校验存在）
        }
    }

    /** shell 探测：Windows 优先 pwsh（PowerShell 7+）回退 powershell.exe；unix 读 $SHELL 兜底 /bin/bash。 */
    static String detectShell() {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("win")) {
            return probePwsh() ? "pwsh" : "powershell.exe";
        }
        String shell = System.getenv("SHELL");
        return (shell == null || shell.isBlank()) ? "/bin/bash" : shell;
    }

    private static volatile Boolean pwshCached;

    /** 探测 pwsh 是否可用（结果缓存，进程级只探一次）。 */
    private static boolean probePwsh() {
        Boolean cached = pwshCached;
        if (cached != null) {
            return cached;
        }
        boolean found;
        try {
            Process p = new ProcessBuilder("pwsh", "--version").start();
            found = p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0;
            p.destroyForcibly();
        } catch (IOException | InterruptedException e) {
            found = false;
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        }
        pwshCached = found;
        return found;
    }

    /**
     * UTF-8 增量装配器：PTY 输出按任意字节边界到达，直接 new String 会把跨包截断的
     * 多字节序列变成替换符（中文输出必现）。保留不完整的尾部字节，等下一包拼齐再解码。
     */
    private static final class Utf8Assembler {
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();

        String decode(byte[] chunk, int len) {
            pending.write(chunk, 0, len);
            byte[] all = pending.toByteArray();
            int end = completeBoundary(all);
            pending.reset();
            pending.write(all, end, all.length - end);
            return new String(all, 0, end, StandardCharsets.UTF_8);
        }

        /** 返回完整可解码前缀长度：末尾若是被截断的多字节序列起点，则截到其前。 */
        private static int completeBoundary(byte[] all) {
            int scanFrom = Math.max(0, all.length - 3);
            for (int i = all.length - 1; i >= scanFrom; i--) {
                if ((all[i] & 0x80) == 0) {
                    return all.length; // ASCII，天然完整
                }
                if ((all[i] & 0xC0) == 0xC0) {
                    int need = sequenceLength(all[i]);
                    return (need > 0 && all.length - i < need) ? i : all.length;
                }
            }
            return all.length;
        }

        private static int sequenceLength(byte lead) {
            int v = lead & 0xFF;
            if ((v & 0xE0) == 0xC0) {
                return 2;
            }
            if ((v & 0xF0) == 0xE0) {
                return 3;
            }
            if ((v & 0xF8) == 0xF0) {
                return 4;
            }
            return -1; // 非法首字节，交给 UTF-8 解码器显示替换符
        }
    }
}
