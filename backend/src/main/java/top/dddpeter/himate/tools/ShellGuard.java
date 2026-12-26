package top.dddpeter.himate.tools;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 命令危险判定门（第三层安全门，PLAN-SHELL-GUARD-SEVERITY）。
 *
 * <p>按破坏范围分两档：{@link Severity#FATAL}（根 / 整盘 / 家目录 / 系统目录级的不可逆操作，
 * 硬拒不可放行）与 {@link Severity#GUARDED}（系统级控制、账户变更、远程执行等，弹卡人工确认）。
 * 判定流水线见 plan §3.2：剥 ssh 远端载荷 → fork 炸弹 / 自定义规则（整条命令）→ 引号感知分段 →
 * 段内归一化（环境变量赋值 / 提权前缀 / 包装器）→ 删除族 / 权限族 / find 走路径锚点，
 * 命令级规则表按平台选组，其余解析不清的段退回今天的旧规则地板（§3.13，只产生弹卡或放行）。
 *
 * <p><b>定位说明</b>：黑名单只是「辅助拦截」，不是沙箱，也不是安全边界——
 * 变量拼接、引号拆分等绕过手法无法穷尽。真正的隔离应交给容器 / 虚拟机 / 受限账户；
 * 本项目的安全主门是总闸、运行模式（off/auto）与本机回环监听。
 *
 * <p><b>ssh 远端载荷豁免</b>（2026-12-09）：{@code ssh host 'remote cmd'} 引号内的命令在
 * <b>远端主机</b>执行，本机黑名单无管辖权——远程 sudo / 重启服务是远端策略，本机拦它属于误伤。
 * 判定前先把 ssh 引号载荷替换为空串，只匹配本机部分。已知取舍：{@code ssh localhost 'sudo …'}
 * 会在本机执行，但需要本地 ssh 免密登录；能免密 ssh 本机的环境里绕过黑名单的手段本就无穷，
 * 不在本门威胁模型内。
 */
@Component
public class ShellGuard {

    /** 危险档位：FATAL 硬拒不可放行；GUARDED 弹卡可放行。 */
    public enum Severity {
        FATAL, GUARDED
    }

    /** 平台：按 os.name 判定，不用 shell 种类（Git Bash 的 bash 在 Windows 与 Linux 上语义不同）。 */
    public enum Platform {
        WINDOWS, UNIX
    }

    /** 门禁判定结果。{@code severity == null} 表示放行。 */
    public record Verdict(boolean allowed, Severity severity, String reason, boolean overridable) {
        static Verdict allow() {
            return new Verdict(true, null, null, true);
        }

        static Verdict fatal(String reason) {
            return new Verdict(false, Severity.FATAL, reason, false);
        }

        static Verdict guarded(String reason) {
            return new Verdict(false, Severity.GUARDED, reason, true);
        }
    }

    private record Rule(String regex, String reason) {
    }

    /** 命令级规则：正则 + 档位 + 原因。 */
    private record CmdRule(Pattern pattern, Severity severity, String reason) {
    }

    // ==================== 通用组（全平台） ====================

    private static final Pattern C1_OVERWRITE_BLOCK_DEVICE =
            Pattern.compile(">\\s*/dev/(?:sd|hd|nvme|vd|mmcblk|disk|xvd)");
    private static final Pattern C2_FORK_BOMB =
            Pattern.compile(":\\s*\\(\\s*\\)\\s*\\{\\s*:\\s*\\|\\s*:\\s*&\\s*\\}\\s*;\\s*:");
    private static final Pattern C6_PIPE_TO_SHELL =
            Pattern.compile("(?i)(?:curl|wget)\\s+[^|]*\\|\\s*(?:ba|z|k)?sh\\b");

    private static final List<CmdRule> COMMON_RULES = List.of(
            new CmdRule(Pattern.compile("^(?:shutdown|reboot|halt|poweroff)(?:\\.exe)?(?:\\s|$)",
                    Pattern.CASE_INSENSITIVE), Severity.GUARDED, "关机/重启"),
            new CmdRule(Pattern.compile("^(?:init|telinit)\\s+[06](?:\\s|$)", Pattern.CASE_INSENSITIVE),
                    Severity.GUARDED, "关机/重启"),
            new CmdRule(Pattern.compile("^(?:nc|ncat|netcat|socat)\\b.*\\s-e\\s", Pattern.CASE_INSENSITIVE),
                    Severity.GUARDED, "反弹 shell"),
            new CmdRule(Pattern.compile("^(?:iex|invoke-expression)\\b", Pattern.CASE_INSENSITIVE),
                    Severity.GUARDED, "PowerShell 动态执行"),
            new CmdRule(Pattern.compile(
                    "(?i)^(?:powershell|pwsh)(?:\\.exe)?\\b[^&|]*\\s-(?:enc|encodedcommand|e)\\b"),
                    Severity.GUARDED, "编码后的 PowerShell 指令"));

    // ==================== Unix 组 ====================

    private static final List<CmdRule> UNIX_RULES = List.of(
            new CmdRule(Pattern.compile("^mkfs(?:\\.\\w+)?\\b", Pattern.CASE_INSENSITIVE),
                    Severity.FATAL, "格式化文件系统"),
            new CmdRule(Pattern.compile("^dd\\b.*\\bof=/dev/", Pattern.CASE_INSENSITIVE),
                    Severity.FATAL, "裸设备写入"),
            new CmdRule(Pattern.compile("^diskutil\\s+erase(?:disk|volume)\\b", Pattern.CASE_INSENSITIVE),
                    Severity.FATAL, "抹盘"),
            new CmdRule(Pattern.compile("^(?:wipefs|blkdiscard)\\b", Pattern.CASE_INSENSITIVE),
                    Severity.FATAL, "抹除文件系统签名"),
            new CmdRule(Pattern.compile(
                    "^(?:useradd|usermod|userdel|groupadd|groupmod|groupdel|passwd|visudo|chpasswd)\\b",
                    Pattern.CASE_INSENSITIVE), Severity.GUARDED, "系统账户变更"),
            new CmdRule(Pattern.compile(
                    "^(?:systemctl|loginctl)\\s+(?:poweroff|reboot|suspend|hibernate|rescue|emergency)\\b",
                    Pattern.CASE_INSENSITIVE), Severity.GUARDED, "电源/运行级控制"),
            new CmdRule(Pattern.compile("^crontab\\s+-r(?:\\s|$)", Pattern.CASE_INSENSITIVE),
                    Severity.GUARDED, "清空 crontab"));

    // ==================== Windows 组 ====================

    private static final List<CmdRule> WINDOWS_RULES = List.of(
            new CmdRule(Pattern.compile("^format\\s+[a-z]:", Pattern.CASE_INSENSITIVE),
                    Severity.FATAL, "格式化磁盘"),
            new CmdRule(Pattern.compile("^dd\\b.*of=\\\\\\\\\\.\\\\physicaldrive\\d*", Pattern.CASE_INSENSITIVE),
                    Severity.FATAL, "裸设备写入"),
            new CmdRule(Pattern.compile("^(?:format-volume|clear-disk|initialize-disk)\\b", Pattern.CASE_INSENSITIVE),
                    Severity.FATAL, "抹盘/格式化卷"),
            new CmdRule(Pattern.compile("^diskpart\\b", Pattern.CASE_INSENSITIVE),
                    Severity.GUARDED, "磁盘分区操作"),
            new CmdRule(Pattern.compile("^bcdedit\\b", Pattern.CASE_INSENSITIVE),
                    Severity.GUARDED, "启动配置修改"),
            new CmdRule(Pattern.compile("^vssadmin\\b", Pattern.CASE_INSENSITIVE),
                    Severity.GUARDED, "卷影副本操作"),
            new CmdRule(Pattern.compile("^reg\\s+(?:delete|add|import|restore|load|unload)\\b",
                    Pattern.CASE_INSENSITIVE), Severity.GUARDED, "注册表修改"),
            new CmdRule(Pattern.compile("^net\\s+(?:user|localgroup|group)\\b", Pattern.CASE_INSENSITIVE),
                    Severity.GUARDED, "系统账户变更"),
            new CmdRule(Pattern.compile("^(?:takeown|icacls|cacls)\\b", Pattern.CASE_INSENSITIVE),
                    Severity.GUARDED, "文件权限/所有者变更"),
            new CmdRule(Pattern.compile(
                    "^(?:schtasks|(?:register|new|set|unregister|enable|disable|start)-scheduledtask)\\b",
                    Pattern.CASE_INSENSITIVE), Severity.GUARDED, "计划任务变更"),
            new CmdRule(Pattern.compile("^(?:sc|net)\\s+(?:delete|config|stop)\\b", Pattern.CASE_INSENSITIVE),
                    Severity.GUARDED, "系统服务变更"),
            new CmdRule(Pattern.compile("^(?:stop-service|start-service|restart-service|set-service|remove-service)\\b",
                    Pattern.CASE_INSENSITIVE), Severity.GUARDED, "系统服务变更"),
            new CmdRule(Pattern.compile("^(?:wevtutil|clear-eventlog)\\b", Pattern.CASE_INSENSITIVE),
                    Severity.GUARDED, "清理/篡改系统日志"),
            new CmdRule(Pattern.compile("^certutil\\b.*-urlcache\\b", Pattern.CASE_INSENSITIVE),
                    Severity.GUARDED, "下载远程文件"),
            new CmdRule(Pattern.compile("^(?:bitsadmin|mshta|forfiles)\\b", Pattern.CASE_INSENSITIVE),
                    Severity.GUARDED, "远程下载/间接执行"),
            new CmdRule(Pattern.compile("^wmic\\b.*\\b(?:delete|call\\s+create)\\b", Pattern.CASE_INSENSITIVE),
                    Severity.GUARDED, "WMI 删除/创建进程"),
            new CmdRule(Pattern.compile("^(?:stop-computer|restart-computer)\\b", Pattern.CASE_INSENSITIVE),
                    Severity.GUARDED, "关机/重启"));

    // ==================== 地板：今天的 30 条旧规则，原样保留（§3.13） ====================

    private static final List<Rule> LEGACY_FLOOR = List.of(
            new Rule("(?i)\\brm\\s+(-[a-zA-Z]*[rf][a-zA-Z]*\\s+)*(/|~|\\*|\\$HOME)\\s*$", "递归删除根/家目录"),
            new Rule("(?i)\\brm\\s+-[a-zA-Z]*r[a-zA-Z]*f?\\s+(/\\s|/\\*|~\\s|~/|\\*\\s*$)", "递归强制删除"),
            new Rule("(?i)\\bmkfs(\\.\\w+)?\\b", "格式化文件系统"),
            new Rule("(?i)\\bdd\\s+.*\\bof=/dev/", "裸设备写入"),
            new Rule("(?i)\\bchmod\\s+-R\\s+777\\s+/\\s*$", "全盘权限放开"),
            new Rule("(?i)>\\s*/dev/(sd|nvme|hd)", "覆盖块设备"),
            new Rule("(?i)(^|[&|;]\\s*|cmd(?:\\.exe)?\\s+/c\\s+)(shutdown|reboot|halt|poweroff)"
                    + "(\\.exe)?(\\s|$)", "关机/重启"),
            new Rule("(?i)(^|[&|;]\\s*)init\\s+0(\\s|$)", "关机/重启"),
            new Rule("(?i)(^|[&|;]\\s*)(sudo|runas)\\b", "需要提权（不在允许范围）"),
            new Rule("(?i)(^|[&|;]\\s*)(useradd|usermod|passwd|visudo|chpasswd)\\b", "系统账户变更"),
            new Rule(":\\s*\\(\\s*\\)\\s*\\{\\s*:\\s*\\|\\s*:\\s*&\\s*\\}\\s*;\\s*:", "fork 炸弹"),
            new Rule("(?i)(curl|wget)\\s+[^|]*\\|\\s*(ba|z|k)?sh\\b", "管道执行远程脚本"),
            new Rule("(?i)(^|\\s)(nc|ncat|netcat)\\s+.*\\s-e\\s+", "反弹 shell"),
            new Rule("(?i)(^|[&|;]\\s*)(del|erase)\\b[^&|]*[\\s/](s|f)\\b", "递归/强制删除（del /s /f）"),
            new Rule("(?i)(^|[&|;]\\s*)(rd|rmdir)\\b[^&|]*[\\s/]s\\b", "递归删除目录（rd /s）"),
            new Rule("(?i)(^|[&|;]\\s*)format\\s+[a-zA-Z]:", "格式化磁盘"),
            new Rule("(?i)(^|[&|;]\\s*)diskpart\\b", "磁盘分区操作"),
            new Rule("(?i)(^|[&|;]\\s*)bcdedit\\b", "启动配置修改"),
            new Rule("(?i)(^|[&|;]\\s*)vssadmin\\b", "卷影副本操作"),
            new Rule("(?i)(^|[&|;]\\s*)reg\\s+(delete|add)\\b", "注册表修改"),
            new Rule("(?i)(^|[&|;]\\s*)(net\\s+user|net\\s+localgroup)\\b", "系统账户变更"),
            new Rule("(?i)(^|[&|;]\\s*)(takeown|icacls)\\b", "文件权限/所有者变更"),
            new Rule("(?i)(^|[&|;]\\s*)schtasks\\b", "计划任务变更"),
            new Rule("(?i)(^|[&|;]\\s*)(sc|net)\\s+(delete|config|stop)\\b", "系统服务变更"),
            new Rule("(?i)(^|[&|;]\\s*)wevtutil\\b", "清理/篡改系统日志"),
            new Rule("(?i)certutil\\b[^&|]*-urlcache\\b", "下载远程文件（certutil）"),
            new Rule("(?i)(^|[&|;]\\s*)(bitsadmin|mshta|forfiles)\\b", "远程下载/间接执行"),
            new Rule("(?i)(^|[&|;]\\s*)wmic\\b[^&|]*\\b(delete|call\\s+create)\\b", "WMI 删除/创建进程"),
            new Rule("(?i)powershell(?:\\.exe)?\\b[^&|]*\\s-(enc|encodedcommand|e)\\b", "编码后的 PowerShell 指令"),
            new Rule("(?i)\\b(iex|invoke-expression)\\b", "PowerShell 动态执行"));

    /** 只读命令白名单：这些命令不执行参数，引号内的文本是数据，跑地板前先抹掉。 */
    private static final List<String> READONLY_HEADS = List.of(
            "echo", "printf", "git", "grep", "rg", "cat", "ls", "dir", "head", "tail", "wc", "type");

    private static final Pattern ENV_ASSIGNMENT = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*=.*");
    private static final Pattern QUOTED = Pattern.compile("^(?:'[^']*'|\"[^\"]*\")$");
    private static final Pattern WS = Pattern.compile("\\s+");

    /** ssh 远端载荷（引号内的远端命令）：判定前剥离，黑名单只管本机命令。 */
    private static final Pattern SSH_REMOTE_PAYLOAD =
            Pattern.compile("(?i)(\\bssh\\s[^'\";|&]*)(?:'[^']*'|\"[^\"]*\")");

    private final Platform platform;
    private final String home;
    private final List<CmdRule> customFatal;
    private final List<CmdRule> customGuarded;
    private final List<Pattern> floor;

    /** Spring 装配：按 os.name 选平台，home 取 user.home。 */
    @Autowired
    public ShellGuard(ShellProperties properties) {
        this(properties, defaultPlatform(), System.getProperty("user.home"));
    }

    /** 测试夹具用：显式注入平台与家目录。 */
    public ShellGuard(ShellProperties properties, Platform platform, String home) {
        this.platform = platform;
        this.home = home;
        this.customFatal = compile(properties.getFatalPatterns(), Severity.FATAL, "命中自定义硬拒规则");
        this.customGuarded = compile(properties.getBlockedPatterns(), Severity.GUARDED, "命中自定义黑名单");
        this.floor = LEGACY_FLOOR.stream().map(r -> Pattern.compile(r.regex())).toList();
    }

    private static Platform defaultPlatform() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                ? Platform.WINDOWS : Platform.UNIX;
    }

    private static List<CmdRule> compile(List<String> regexes, Severity severity, String reason) {
        List<CmdRule> out = new ArrayList<>();
        if (regexes == null) {
            return out;
        }
        for (String regex : regexes) {
            if (regex != null && !regex.isBlank()) {
                out.add(new CmdRule(Pattern.compile(regex), severity, reason));
            }
        }
        return out;
    }

    // ==================== 判定入口 ====================

    /** 判定命令：先剥 ssh 远端载荷，只判本机部分。 */
    public Verdict check(String command) {
        if (command == null || command.isBlank()) {
            return Verdict.fatal("命令为空");
        }
        String local = SSH_REMOTE_PAYLOAD.matcher(command).replaceAll("$1''");
        if (C2_FORK_BOMB.matcher(local).find()) {
            return Verdict.fatal("fork 炸弹");
        }
        for (CmdRule r : customFatal) {
            if (r.pattern().matcher(local).find()) {
                return Verdict.fatal(r.reason());
            }
        }
        // C6 管道执行远程脚本：跨段形态（curl … | sh），必须在分段前对整条命令判
        if (C6_PIPE_TO_SHELL.matcher(maskedIfReadonly(local)).find()) {
            return Verdict.guarded("管道执行远程脚本");
        }
        Verdict custom = null;
        for (CmdRule r : customGuarded) {
            if (r.pattern().matcher(local).find()) {
                custom = Verdict.guarded(r.reason());
                break;
            }
        }
        Verdict worst = null;
        for (String segment : split(local)) {
            Verdict v = judgeSegment(segment);
            if (v != null) {
                worst = worse(worst, v);
                if (worst.severity() == Severity.FATAL) {
                    return worst;
                }
            }
        }
        return worst != null ? worst : custom != null ? custom : Verdict.allow();
    }

    /** 分段判定：整文本规则先判，再归一化，再按段首分派。 */
    private Verdict judgeSegment(String segment) {
        return judgeSegment(segment, 0);
    }

    private Verdict judgeSegment(String segment, int depth) {
        if (C1_OVERWRITE_BLOCK_DEVICE.matcher(segment).find()) {
            return Verdict.fatal("覆盖块设备");
        }
        String text = segment;
        String before;
        int rounds = 0;
        do {
            before = text;
            text = normalize(text);
            rounds++;
        } while (!text.equals(before) && rounds < 6);
        if (text.isBlank()) {
            // 剥完只剩提权前缀本身：sudo --version / sudo -l 是查询；sudo -i / su 进交互 shell 由 normalize 判
            return normalizeVerdict(segment);
        }
        if (!text.equals(segment.trim()) && depth < 6) {
            // 包装器剥壳后内层的操作符已在引号之外：对内层重切分段重判
            Verdict inner = null;
            for (String part : split(text)) {
                inner = worse(inner, judgeSegment(part, depth + 1));
                if (inner != null && inner.severity() == Severity.FATAL) {
                    return inner;
                }
            }
            if (inner != null) {
                return inner;
            }
            return normalizeVerdict(segment);
        }
        // 段首是提权前缀但没剥出内层（su 不带 -c / sudo -i）：按 C10 判是否进交互 shell
        if (isPrivilegeHead(segment)) {
            Verdict v = normalizeVerdict(segment);
            if (v != null) {
                return v;
            }
        }
        List<String> tokens = tokenize(text);
        String head = tokens.isEmpty() ? "" : tokens.get(0).toLowerCase(Locale.ROOT);
        List<String> rest = tokens.subList(Math.min(1, tokens.size()), tokens.size());
        // 全路径调用（C:\Windows\System32\shutdown.exe /s）：剥掉目录前缀按命令名判
        String bare = bareName(head);
        String matchText = bare.equals(head) ? text : bare + " " + String.join(" ", rest);
        if (ShellPathAnchor.DELETE_FAMILY.contains(bare)) {
            return levelToVerdict(ShellPathAnchor.judgeDelete(bare, rest, platform, home));
        }
        if (bare.equals("chmod")) {
            return levelToVerdict(ShellPathAnchor.judgeChmod(rest, platform, home));
        }
        if (bare.equals("find")) {
            return levelToVerdict(ShellPathAnchor.judgeFind(rest, platform, home));
        }
        for (CmdRule r : COMMON_RULES) {
            if (r.pattern().matcher(matchText).find()) {
                return toVerdict(r);
            }
        }
        for (CmdRule r : platformRules()) {
            if (r.pattern().matcher(matchText).find()) {
                return toVerdict(r);
            }
        }
        // 段首是提权前缀 / 包装器 = 解析清楚，不走地板（sudo X 与 X 同判；已剥壳的不再跑地板）
        if (isPrivilegeHead(segment) || isWrapperHead(segment)) {
            return null;
        }
        return legacyFloor(segment);
    }

    /** 提权进入交互 shell（C10）：sudo -i / -s / --login / --shell、sudo <shell>、su 不带 -c。 */
    private Verdict normalizeVerdict(String segment) {
        List<String> tokens = tokenize(segment);
        String head = tokens.isEmpty() ? "" : tokens.get(0).toLowerCase(Locale.ROOT);
        if (head.equals("su")) {
            boolean hasCommand = false;
            for (int i = 1; i < tokens.size(); i++) {
                if (tokens.get(i).equals("-c") || tokens.get(i).equals("--command")) {
                    hasCommand = true;
                    break;
                }
            }
            return hasCommand ? null : Verdict.guarded("提权进入交互 shell");
        }
        if (!head.equals("sudo") && !head.equals("doas")) {
            return null;
        }
        for (int i = 1; i < tokens.size(); i++) {
            String t = tokens.get(i).toLowerCase(Locale.ROOT);
            if (t.equals("-i") || t.equals("-s") || t.equals("--login") || t.equals("--shell")) {
                return Verdict.guarded("提权进入交互 shell");
            }
            if (!t.startsWith("-")) {
                return SHELL_WRAPPERS.contains(t) ? Verdict.guarded("提权进入交互 shell") : null;
            }
        }
        return null;
    }

    private static boolean isPrivilegeHead(String segment) {
        String head = tokenize(segment).stream().findFirst().orElse("").toLowerCase(Locale.ROOT);
        return head.equals("sudo") || head.equals("doas") || head.equals("su") || head.equals("runas");
    }

    private static boolean isWrapperHead(String segment) {
        List<String> tokens = tokenize(segment);
        if (tokens.size() < 2) {
            return false;
        }
        String head = tokens.get(0).toLowerCase(Locale.ROOT);
        String second = tokens.get(1);
        if (head.equals("cmd")) {
            return second.equalsIgnoreCase("/c") || second.equalsIgnoreCase("/k");
        }
        if (head.equals("powershell") || head.equals("pwsh")) {
            for (int i = 1; i < tokens.size(); i++) {
                if (tokens.get(i).equalsIgnoreCase("-command") || tokens.get(i).equals("-c")) {
                    return true;
                }
            }
            return false;
        }
        return SHELL_WRAPPERS.contains(head) && isShellC(second);
    }

    private static boolean isShellC(String second) {
        return second.equals("-c") || (second.length() > 1 && second.startsWith("-") && !second.startsWith("--")
                && second.indexOf('c') >= 1);
    }

    /** 剥掉全路径调用的目录前缀与 .exe 后缀：C:\Windows\System32\shutdown.exe → shutdown。 */
    private static String bareName(String head) {
        String s = head;
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        if (slash >= 0) {
            s = s.substring(slash + 1);
        }
        if (s.toLowerCase(Locale.ROOT).endsWith(".exe")) {
            s = s.substring(0, s.length() - 4);
        }
        return s;
    }

    private List<CmdRule> platformRules() {
        return platform == Platform.WINDOWS ? WINDOWS_RULES : UNIX_RULES;
    }

    private static Verdict toVerdict(CmdRule r) {
        return r.severity() == Severity.FATAL ? Verdict.fatal(r.reason()) : Verdict.guarded(r.reason());
    }

    private static Verdict levelToVerdict(ShellPathAnchor.Level level) {
        return switch (level) {
            case FATAL -> Verdict.fatal("破坏范围为根/整盘/家目录/系统目录");
            case GUARDED -> Verdict.guarded("清空当前目录/上级目录");
            case ALLOW -> null;
        };
    }

    /** §3.13 兜底：只产生 guarded 或放行，不产生 fatal。 */
    private Verdict legacyFloor(String segment) {
        String text = maskedIfReadonly(segment);
        for (int i = 0; i < floor.size(); i++) {
            if (floor.get(i).matcher(text).find()) {
                return Verdict.guarded(LEGACY_FLOOR.get(i).reason());
            }
        }
        return null;
    }

    /** 段首在只读白名单里时抹掉引号内的文本（引号里的 rm -rf / 是数据），否则原样。 */
    private static String maskedIfReadonly(String segment) {
        String head = tokenize(segment).stream().findFirst().orElse("");
        if (!READONLY_HEADS.contains(head.toLowerCase(Locale.ROOT))) {
            return segment;
        }
        StringBuilder sb = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                sb.append(c);
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                sb.append(c);
            } else {
                sb.append(inSingle || inDouble ? ' ' : c);
            }
        }
        return sb.toString();
    }

    // ==================== 分段 ====================

    /** 引号感知分段：按 ; && || | & 换行、反引号、( ) 切段，引号内的操作符不切。 */
    static List<String> split(String command) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
                cur.append(c);
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
                cur.append(c);
            } else if (inSingle || inDouble) {
                cur.append(c);
            } else if (c == ';' || c == '\n' || c == '(' || c == ')' || c == '`') {
                flush(cur, out);
            } else if (c == '&' || c == '|') {
                if (i + 1 < command.length() && command.charAt(i + 1) == c) {
                    i++;
                }
                flush(cur, out);
            } else {
                cur.append(c);
            }
        }
        flush(cur, out);
        return out;
    }

    private static void flush(StringBuilder cur, List<String> out) {
        String s = cur.toString().trim();
        if (!s.isEmpty()) {
            out.add(s);
        }
        cur.setLength(0);
    }

    // ==================== 段内归一化 ====================

    /** 剥头部环境变量赋值 → 剥提权前缀 → 剥包装器 → 剥一层整体引号。 */
    private String normalize(String segment) {
        String text = segment.trim();
        String head = tokenize(text).stream().findFirst().orElse("");
        while (ENV_ASSIGNMENT.matcher(head).find()) {
            text = text.substring(head.length()).trim();
            head = tokenize(text).stream().findFirst().orElse("");
        }
        if (head.isEmpty()) {
            return text;
        }
        String lower = head.toLowerCase(Locale.ROOT);
        if (lower.equals("sudo") || lower.equals("doas")) {
            return stripSudo(text);
        }
        if (lower.equals("su")) {
            return stripSu(text);
        }
        if (lower.equals("runas")) {
            return stripRunas(text);
        }
        return stripWrapper(text, lower);
    }

    /** sudo / doas：剥掉命令名与全部选项（带值短选项连同值一起剥）。 */
    private static String stripSudo(String text) {
        List<String> tokens = tokenize(text);
        int i = 1;
        while (i < tokens.size()) {
            String t = tokens.get(i);
            if (t.equals("--")) {
                i++;
                break;
            }
            if (t.startsWith("--")) {
                if (t.equals("--user=") || t.contains("=")) {
                    i++;
                    continue;
                }
                i++;
                continue;
            }
            if (t.startsWith("-") && t.length() > 1) {
                String opt = t.toLowerCase(Locale.ROOT);
                boolean takesValue = opt.length() == 2 && "ugpcdrthra".indexOf(opt.charAt(1)) >= 0;
                i += takesValue ? 2 : 1;
                continue;
            }
            break;
        }
        return join(tokens.subList(i, tokens.size()));
    }

    /** su：带 -c / --command → 其后是命令；不带 → 返回空串（进登录 shell，由 normalizeVerdict 判 GUARDED）。 */
    private static String stripSu(String text) {
        List<String> tokens = tokenize(text);
        for (int i = 1; i < tokens.size(); i++) {
            String t = tokens.get(i);
            if (t.equals("-c") || t.equals("--command")) {
                return i + 1 < tokens.size() ? tokens.get(i + 1) : "";
            }
        }
        return "";
    }

    /** runas：剥掉 /x 选项，剩余部分判级。 */
    private static String stripRunas(String text) {
        List<String> tokens = tokenize(text);
        int i = 1;
        while (i < tokens.size() && tokens.get(i).startsWith("/")) {
            i++;
        }
        return join(tokens.subList(i, tokens.size()));
    }

    /**
     * 包装器（一期）：cmd /c|/k；powershell / pwsh + -Command；sh / bash / zsh / dash / ksh / fish / csh / tcsh + -c。
     * 不是包装器时返回原文。剥壳后由调用方重新分段重判。
     */
    private static String stripWrapper(String text, String lowerHead) {
        List<String> tokens = tokenize(text);
        if (tokens.size() < 2) {
            return text;
        }
        if (lowerHead.equals("cmd")) {
            if (tokens.get(1).equalsIgnoreCase("/c") || tokens.get(1).equalsIgnoreCase("/k")) {
                return join(tokens.subList(2, tokens.size()));
            }
            return text;
        }
        if (lowerHead.equals("powershell") || lowerHead.equals("pwsh")) {
            for (int i = 1; i < tokens.size(); i++) {
                String t = tokens.get(i);
                if (t.equalsIgnoreCase("-command") || t.equals("-c")) {
                    return join(tokens.subList(i + 1, tokens.size()));
                }
            }
            return text;
        }
        if (SHELL_WRAPPERS.contains(lowerHead)) {
            String second = tokens.get(1);
            if (second.equals("-c") || (second.length() > 1 && second.startsWith("-") && !second.startsWith("--")
                    && second.indexOf('c') >= 1)) {
                return join(tokens.subList(2, tokens.size()));
            }
        }
        return text;
    }

    private static final List<String> SHELL_WRAPPERS = List.of(
            "sh", "bash", "zsh", "dash", "ksh", "fish", "csh", "tcsh");

    private static String join(List<String> tokens) {
        return String.join(" ", tokens);
    }

    // ==================== 词法 ====================

    /** 简单词法：按空白切，引号内的空白不切，去外层引号。 */
    static List<String> tokenize(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return out;
        }
        StringBuilder cur = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\'' && !inDouble) {
                inSingle = !inSingle;
            } else if (c == '"' && !inSingle) {
                inDouble = !inDouble;
            } else if (Character.isWhitespace(c) && !inSingle && !inDouble) {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) {
            out.add(cur.toString());
        }
        return out;
    }

    private static Verdict worse(Verdict a, Verdict b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.severity() == Severity.FATAL ? a : b;
    }
}
