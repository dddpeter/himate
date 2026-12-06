package top.dddpeter.himate.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Windows shell 探测与选择：优先 bash → PowerShell → cmd，兜底 cmd。
 *
 * <p>背景：此前 Windows 恒用 {@code cmd /c}，heredoc/引号/换行转义易错且 CJK 输出按
 * OEM 码页解码乱码。本类把 shell 选择收敛到一处：
 * <ul>
 *   <li>{@code auto}：按优先级探测——PATH 上的 bash（Git Bash/MSYS2 原生）、
 *       PowerShell（PATH 命中或系统默认安装路径）、cmd 兜底；
 *   <li>关键字 {@code bash}/{@code powershell}/{@code cmd}：直选，不可用时沿链降级；
 *   <li>自定义可执行文件路径：直选（按 {@code -c} 语法调用），不可用时走降级链。</li>
 * </ul>
 *
 * <p><b>WSL 排除</b>：{@code %SystemRoot%\System32\bash.exe} 是 WSL 启动器（Linux 世界
 * 视图，文件系统/命令语义完全不同），探测时跳过——只认 Git Bash/MSYS2 等原生 Windows bash。
 *
 * <p><b>安全说明</b>：本类只决定「用哪个 shell 进程跑」，不触碰三层安全门
 * （总闸/模式/黑名单）：黑名单按命令文本匹配，与 shell 种类无关；PowerShell
 * argv 前缀固定为 {@code -NoProfile -NonInteractive}，不引入新的可注入面。
 *
 * <p>纯静态无状态，探测环境经 {@link ShellEnv} 抽象注入，单测不起真进程。
 */
public final class ShellLocator {

    private static final Logger log = LoggerFactory.getLogger(ShellLocator.class);

    /** 合法关键字（小写）。 */
    private static final Set<String> KEYWORDS = Set.of("auto", "bash", "powershell", "cmd");

    /** PowerShell 输出强制 UTF-8（重定向场景修 CJK 乱码）。 */
    private static final String PS_UTF8_PREFIX = "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; ";

    private static final String PS_DEFAULT_RELATIVE = "System32\\WindowsPowerShell\\v1.0\\powershell.exe";

    private ShellLocator() {
    }

    /** 解析结果：shell 种类 + 可执行文件路径（sh/cmd 用裸命令名，executable 为 null）。 */
    public record ResolvedShell(String kind, String executable) {

        /** 组装可直接交给 ProcessBuilder 的完整 argv。 */
        public String[] argv(String command) {
            return switch (kind) {
                case "sh" -> new String[]{"sh", "-c", command};
                case "cmd" -> new String[]{"cmd.exe", "/c", command};
                case "bash" -> new String[]{executable, "-c", command};
                case "powershell" -> new String[]{executable, "-NoProfile", "-NonInteractive",
                        "-Command", PS_UTF8_PREFIX + command};
                default -> throw new IllegalStateException("未知 shell kind: " + kind);
            };
        }

        /** 展示名（含路径），用于设置界面「当前实际使用」。 */
        public String display() {
            return executable == null ? kind : kind + " (" + executable + ")";
        }
    }

    /** 探测环境抽象（测试注入假实现；生产用 {@link #realEnv(String)}）。 */
    public interface ShellEnv {

        boolean windows();

        /** PATH 变量原始值（Windows 分号分隔）。 */
        String pathVar();

        /** %SystemRoot%（如 C:\Windows），空时按 C:\Windows 处理。 */
        String systemRoot();

        boolean isRegularFile(String absolutePath);
    }

    /** 生产环境：windows 标志与可执行文件判定读真实系统；PATH 用子进程将看到的合并值。 */
    public static ShellEnv realEnv(String mergedPath) {
        return new ShellEnv() {
            @Override
            public boolean windows() {
                return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
            }

            @Override
            public String pathVar() {
                return mergedPath == null ? "" : mergedPath;
            }

            @Override
            public String systemRoot() {
                String root = System.getenv("SystemRoot");
                return root == null || root.isBlank() ? "C:\\Windows" : root;
            }

            @Override
            public boolean isRegularFile(String absolutePath) {
                return Files.isRegularFile(Path.of(absolutePath));
            }
        };
    }

    /**
     * 按配置解析实际使用的 shell。
     *
     * @param config auto / bash / powershell / cmd / 自定义可执行文件路径（关键字比较大小写不敏感）
     * @param env    探测环境
     */
    public static ResolvedShell resolve(String config, ShellEnv env) {
        if (!env.windows()) {
            return new ResolvedShell("sh", null);
        }
        String v = config == null ? "" : config.trim();
        String keyword = KEYWORDS.stream().filter(v::equalsIgnoreCase).findFirst().orElse("");
        if (!v.isBlank() && keyword.isEmpty() && env.isRegularFile(v)) {
            // 自定义路径直选：按 bash 语法 -c 调用
            return new ResolvedShell("bash", v);
        }
        if (!v.isBlank() && keyword.isEmpty()) {
            log.warn("配置的 shell 不可用（{}），按 bash→PowerShell→cmd 降级", v);
        }
        ResolvedShell resolved = probeChain(keyword, env);
        if (!keyword.isEmpty() && !"auto".equals(keyword) && !resolved.kind().equals(keyword)) {
            log.warn("配置的 shell（{}）不可用，降级为 {}", keyword, resolved.display());
        }
        return resolved;
    }

    /** 沿降级链探测：显式关键字从自身起，auto/空/自定义路径走全链。 */
    private static ResolvedShell probeChain(String keyword, ShellEnv env) {
        List<String> chain = switch (keyword) {
            case "cmd" -> List.of("cmd");
            case "powershell" -> List.of("powershell", "cmd");
            case "bash" -> List.of("bash", "powershell", "cmd");
            default -> List.of("bash", "powershell", "cmd");
        };
        for (String kind : chain) {
            switch (kind) {
                case "bash":
                    String bash = probeBash(env);
                    if (bash != null) {
                        return new ResolvedShell("bash", bash);
                    }
                    break;
                case "powershell":
                    String ps = probePowershell(env);
                    if (ps != null) {
                        return new ResolvedShell("powershell", ps);
                    }
                    break;
                default:
                    return new ResolvedShell("cmd", null);
            }
        }
        return new ResolvedShell("cmd", null);
    }

    /** PATH 上找原生 bash.exe；System32 下的 WSL 启动器跳过。 */
    private static String probeBash(ShellEnv env) {
        for (String dir : pathDirs(env)) {
            String candidate = join(dir, "bash.exe");
            if (env.isRegularFile(candidate) && !isWslLauncher(candidate, env)) {
                return candidate;
            }
        }
        return null;
    }

    /** PowerShell：PATH 命中优先，否则用系统默认安装路径。 */
    private static String probePowershell(ShellEnv env) {
        for (String dir : pathDirs(env)) {
            String candidate = join(dir, "powershell.exe");
            if (env.isRegularFile(candidate)) {
                return candidate;
            }
        }
        String fallback = join(systemRoot(env), PS_DEFAULT_RELATIVE);
        return env.isRegularFile(fallback) ? fallback : null;
    }

    private static boolean isWslLauncher(String candidate, ShellEnv env) {
        String system32 = join(systemRoot(env), "System32");
        return normalize(candidate).startsWith(normalize(system32) + "\\");
    }

    private static String systemRoot(ShellEnv env) {
        String root = env.systemRoot();
        return root == null || root.isBlank() ? "C:\\Windows" : root;
    }

    private static List<String> pathDirs(ShellEnv env) {
        String path = env.pathVar();
        if (path == null || path.isBlank()) {
            return List.of();
        }
        return Arrays.stream(path.split(";"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static String join(String dir, String name) {
        return dir.endsWith("\\") || dir.endsWith("/") ? dir + name : dir + "\\" + name;
    }

    private static String normalize(String path) {
        return path.toLowerCase(Locale.ROOT).replace('/', '\\');
    }
}
