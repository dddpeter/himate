package top.dddpeter.himate.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.system.ApplicationHome;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.HiMateApplication;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 开机自启（设置 → 运行环境）：把桌面壳（himate.exe/himate）注册为登录自启项，
 * 三平台原生机制，OS 即事实源（不落 app_config——条目被用户手动删除时状态如实反映）：
 * <ul>
 *   <li>Windows：{@code HKCU\...\CurrentVersion\Run} 的 {@code HiMate} 值（reg add/query/delete，
 *       HKCU 无需提权）；</li>
 *   <li>Linux：XDG autostart {@code ~/.config/autostart/himate.desktop}（尊重 XDG_CONFIG_HOME）；</li>
 *   <li>macOS：LaunchAgent {@code ~/Library/LaunchAgents/top.dddpeter.himate.plist}（RunAtLoad，
 *       写文件即可，下次登录由 launchd 加载）。</li>
 * </ul>
 *
 * <p>自启项统一带 {@code --minimized} 参数：开机后静默驻留托盘，不抢焦点弹窗
 * （壳侧解析该参数，后端就绪后跳过 show）。状态查询比对条目内容与当前 exe 路径，
 * 不一致（如换目录重装）视为未启用，再次开启即按新路径重写。
 *
 * <p>exe 定位：从 {@link ApplicationHome}（打包时 = {@code <root>/resources}）向上逐级
 * 找 {@code himate.exe}/{@code himate}（macOS 额外试 {@code Contents/MacOS/himate} bundle 布局），
 * 最多 6 级；开发环境（mvn 运行，target/classes 起步）找不到 → supported=false，开关置灰。
 *
 * <p>安全面：写入内容 = 固定模板 + 服务端推导的 exe 路径，绝不接受客户端传入路径；
 * 端点由 LocalOnlyFilter 限定回环。
 */
@Component
public class AutoStartService {

    private static final Logger log = LoggerFactory.getLogger(AutoStartService.class);

    /** Windows 自启所在注册表键（HKCU 用户级，无需提权）。 */
    static final String RUN_KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run";
    /** Run 键值名（开始菜单安装的常见做法 = 用产品名）。 */
    static final String RUN_VALUE_NAME = "HiMate";
    /** 自启统一携带的参数：壳侧据此静默启动到托盘。 */
    static final String LAUNCH_ARG = "--minimized";
    /** Linux XDG autostart 文件名。 */
    static final String LINUX_ENTRY_NAME = "himate.desktop";
    /** macOS LaunchAgent 文件名（Label 同名）。 */
    static final String MAC_PLIST_NAME = "top.dddpeter.himate.plist";
    /** 壳的可执行文件名（mainBinaryName 对齐）。 */
    private static final String EXE_WINDOWS = "himate.exe";
    private static final String EXE_UNIX = "himate";
    /** 从 jar 目录向上找 exe 的最大层数。 */
    private static final int MAX_WALK_UP = 6;

    private static final boolean WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    private static final boolean MAC =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");

    /** 开机自启状态：supported=当前环境有可注册的壳 exe；enabled=OS 条目存在且指向当前 exe。 */
    public record Status(boolean supported, boolean enabled, String exePath) {}

    // ==================== 公共 API ====================

    /** 查询当前状态（每次实查 OS，无缓存）。 */
    public Status status() {
        return status(defaultHomeDir(), RUN_VALUE_NAME);
    }

    /** 开/关开机自启（幂等：重复开 = 按当前 exe 重写）。 */
    public void setEnabled(boolean enable) {
        setEnabled(enable, defaultHomeDir(), RUN_VALUE_NAME);
    }

    Status status(Path homeDir, String winValueName) {
        Path exe = resolveExe();
        if (exe == null) {
            return new Status(false, false, null);
        }
        boolean enabled;
        if (isWindows()) {
            String data = windowsQueryValue(winValueName);
            enabled = data != null && data.contains(exe.toString());
        } else {
            enabled = entryMatches(entryFile(homeDir, isMac()), exe);
        }
        return new Status(true, enabled, exe.toString());
    }

    void setEnabled(boolean enable, Path homeDir, String winValueName) {
        if (!enable) {
            if (isWindows()) {
                windowsDeleteValue(winValueName);
            } else {
                removeEntryFile(entryFile(homeDir, isMac()));
            }
            log.info("开机自启已关闭（os={}）", System.getProperty("os.name"));
            return;
        }
        Path exe = resolveExe();
        if (exe == null) {
            throw new IllegalArgumentException("仅桌面安装版支持开机自启（当前为开发环境运行）");
        }
        if (isWindows()) {
            windowsWriteValue(winValueName, windowsRunValueData(exe));
        } else {
            writeEntryFile(entryFile(homeDir, isMac()), exe);
        }
        log.info("开机自启已开启: exe={} arg={}", exe, LAUNCH_ARG);
    }

    /**
     * Run 键值数据（纯函数，供单测）：目标存储形态 {@code "路径" --minimized}（引号包路径，
     * 路径含空格的安装目录下不带引号会被错误切分）。Java ProcessBuilder 不转义内嵌引号，
     * 裸引号经 MSVCRT 命令行解析会被吞掉（0.2.6 实测注册表值丢引号）——这里以
     * {@code \"} 形式给出，原样穿透解析后 reg 收到的即带引号的完整数据。
     */
    static String windowsRunValueData(Path exe) {
        return "\\\"" + exe + "\\\" " + LAUNCH_ARG;
    }

    /** 用户主目录（Linux/macOS 条目落盘基准；包内可注入以便测试）。 */
    static Path defaultHomeDir() {
        return Path.of(System.getProperty("user.home"));
    }

    /** 平台判定（测试覆写以在其他 OS 上模拟目标平台文件分支）。 */
    protected boolean isWindows() {
        return WINDOWS;
    }

    protected boolean isMac() {
        return MAC;
    }

    /** 壳 exe 定位起点：打包时 = <root>/resources；开发时 = target/classes。测试可覆写。 */
    protected Path appHome() {
        return new ApplicationHome(HiMateApplication.class).getDir().toPath();
    }

    /** 定位壳 exe；找不到返回 null（开发环境常态）。 */
    private Path resolveExe() {
        return resolveExe(appHome(), isWindows(), isMac(), binFallbacks());
    }

    /** Linux 标准 bin 兜底目录（测试覆写为空/临时目录，避免命中真机安装）。 */
    protected List<String> binFallbacks() {
        return DEFAULT_BIN_FALLBACKS;
    }

    // ==================== exe 定位（纯函数，供单测） ====================

    /** Linux deb/rpm 布局的标准 bin 目录：壳装在 PATH 上，安装根目录里没有 exe。 */
    static final List<String> DEFAULT_BIN_FALLBACKS = List.of("/usr/bin", "/usr/local/bin");

    /**
     * 从 appHome 向上逐级找壳可执行文件：Windows 找 {@code himate.exe}；
     * Linux 找 {@code himate}；macOS 先试 bundle 布局 {@code <level>/Contents/MacOS/himate}
     * 再试裸 {@code himate}。首层命中即返回。
     *
     * <p>Linux 补充：deb/rpm 把壳装进 {@code /usr/bin}（PATH 标准目录），安装根
     * {@code /usr/lib/HiMate} 里只有 resources——向上走永远查不到，故 walk-up 落空后
     * 逐个试 {@code binFallbacks}（默认 {@code /usr/bin}、{@code /usr/local/bin}）。
     */
    /** 三参便利重载（既有单测口径）：用默认 bin 兜底列表。 */
    static Path resolveExe(Path appHome, boolean windows, boolean mac) {
        return resolveExe(appHome, windows, mac, DEFAULT_BIN_FALLBACKS);
    }

    static Path resolveExe(Path appHome, boolean windows, boolean mac, List<String> binFallbacks) {
        Path cur = appHome;
        for (int i = 0; i < MAX_WALK_UP && cur != null; i++, cur = cur.getParent()) {
            if (windows) {
                Path p = cur.resolve(EXE_WINDOWS);
                if (Files.isRegularFile(p)) {
                    return p;
                }
                continue;
            }
            if (mac) {
                Path p = cur.resolve("Contents").resolve("MacOS").resolve(EXE_UNIX);
                if (Files.isRegularFile(p)) {
                    return p;
                }
            }
            Path p = cur.resolve(EXE_UNIX);
            if (Files.isRegularFile(p)) {
                return p;
            }
        }
        if (!windows) {
            for (String dir : binFallbacks) {
                Path p = Path.of(dir).resolve(EXE_UNIX);
                if (Files.isRegularFile(p)) {
                    return p;
                }
            }
        }
        return null;
    }

    // ==================== 条目文件（Linux/macOS，纯文件操作，供单测） ====================

    /** 平台对应的条目文件路径。 */
    static Path entryFile(Path homeDir, boolean mac) {
        return mac ? macEntryFile(homeDir) : linuxEntryFile(homeDir);
    }

    /** Linux XDG autostart 条目：$XDG_CONFIG_HOME 优先，缺省 ~/.config/autostart/himate.desktop。 */
    static Path linuxEntryFile(Path homeDir) {
        String xdg = System.getenv("XDG_CONFIG_HOME");
        Path base = (xdg == null || xdg.isBlank()) ? homeDir.resolve(".config") : Path.of(xdg);
        return base.resolve("autostart").resolve(LINUX_ENTRY_NAME);
    }

    /** macOS LaunchAgent 条目：~/Library/LaunchAgents/top.dddpeter.himate.plist。 */
    static Path macEntryFile(Path homeDir) {
        return homeDir.resolve("Library").resolve("LaunchAgents").resolve(MAC_PLIST_NAME);
    }

    /** 条目存在且内容指向当前 exe（路径漂移 = 视为未启用）。 */
    static boolean entryMatches(Path file, Path exe) {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try {
            return Files.readString(file).contains(exe.toString());
        } catch (IOException e) {
            log.debug("自启条目读取失败: {} {}", file, e.getMessage());
            return false;
        }
    }

    /** 写条目文件（目录自动创建；覆盖旧内容 = 幂等 + 路径漂移自愈）。 */
    static void writeEntryFile(Path file, Path exe) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, MAC ? plistContent(exe) : desktopEntryContent(exe));
        } catch (IOException e) {
            throw new IllegalStateException("写入自启条目失败 " + file + ": " + e.getMessage(), e);
        }
    }

    /** 删条目文件（不存在 = 已是目标态，幂等）。 */
    static void removeEntryFile(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new IllegalStateException("删除自启条目失败 " + file + ": " + e.getMessage(), e);
        }
    }

    /** Linux .desktop 条目内容（Exec 路径带引号，支持空格）。 */
    static String desktopEntryContent(Path exe) {
        return "[Desktop Entry]\n"
                + "Type=Application\n"
                + "Name=HiMate\n"
                + "Comment=HiMate 数字员工\n"
                + "Exec=\"" + exe + "\" " + LAUNCH_ARG + "\n"
                + "Terminal=false\n"
                + "X-GNOME-Autostart-enabled=true\n";
    }

    /** macOS LaunchAgent plist 内容（RunAtLoad = 登录即拉起；不即时 launchctl load）。 */
    static String plistContent(Path exe) {
        String escaped = exe.toString()
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" "
                + "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                + "<plist version=\"1.0\">\n"
                + "<dict>\n"
                + "  <key>Label</key><string>" + MAC_PLIST_NAME.replace(".plist", "") + "</string>\n"
                + "  <key>ProgramArguments</key>\n"
                + "  <array>\n"
                + "    <string>" + escaped + "</string>\n"
                + "    <string>" + LAUNCH_ARG + "</string>\n"
                + "  </array>\n"
                + "  <key>RunAtLoad</key><true/>\n"
                + "</dict>\n"
                + "</plist>\n";
    }

    // ==================== Windows 注册表（照 SubprocessEnv 模式） ====================

    /** 查 Run 键值数据；值不存在返回 null，其他失败按 null 降级（状态=未启用）。 */
    private String windowsQueryValue(String valueName) {
        try {
            CmdResult r = runCommand(List.of("reg", "query", RUN_KEY, "/v", valueName));
            if (r.exit() != 0) {
                return null; // reg query 查无此值 exit=1，常态
            }
            Map<String, String> parsed = SubprocessEnv.parseRegQueryOutput(r.output());
            for (Map.Entry<String, String> e : parsed.entrySet()) {
                if (e.getKey().equalsIgnoreCase(valueName)) {
                    return e.getValue();
                }
            }
            return null;
        } catch (Exception e) {
            log.debug("开机自启注册表查询失败（按未启用处理）: {}", e.getMessage());
            return null;
        }
    }

    private void windowsWriteValue(String valueName, String data) {
        try {
            CmdResult r = runCommand(List.of(
                    "reg", "add", RUN_KEY, "/v", valueName, "/t", "REG_SZ", "/d", data, "/f"));
            if (r.exit() != 0) {
                throw new IllegalStateException("注册自启项失败: " + r.output().strip());
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("注册自启项失败: " + e.getMessage(), e);
        }
    }

    private void windowsDeleteValue(String valueName) {
        try {
            CmdResult r = runCommand(List.of("reg", "delete", RUN_KEY, "/v", valueName, "/f"));
            // 值本就不存在 = 已是目标态；其余非零退出才算失败
            if (r.exit() != 0 && !r.output().contains("找不到")
                    && !r.output().toLowerCase(Locale.ROOT).contains("unable to find")) {
                throw new IllegalStateException("移除自启项失败: " + r.output().strip());
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("移除自启项失败: " + e.getMessage(), e);
        }
    }

    /** reg 命令执行结果。 */
    private record CmdResult(int exit, String output) {}

    /**
     * 跑一条外部命令（固定参数数组，无 shell），5 秒超时强杀。
     * 输出解码复用 SubprocessEnv 的控制台解码（OEM/GBK 回退）。
     */
    private static CmdResult runCommand(List<String> cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).start();
        boolean finished = p.waitFor(5, TimeUnit.SECONDS);
        if (!finished) {
            p.destroyForcibly();
            throw new IllegalStateException("命令超时: " + cmd.get(0));
        }
        String out;
        try (InputStream in = p.getInputStream()) {
            out = SubprocessEnv.decodeConsole(in.readAllBytes());
        }
        try (InputStream in = p.getErrorStream()) {
            String err = SubprocessEnv.decodeConsole(in.readAllBytes());
            if (!err.isBlank()) {
                out = out.isBlank() ? err : out + "\n" + err;
            }
        }
        return new CmdResult(p.exitValue(), out);
    }
}
