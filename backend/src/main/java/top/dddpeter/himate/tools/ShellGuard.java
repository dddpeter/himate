package top.dddpeter.himate.tools;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 命令黑名单门（第三层安全门）。
 *
 * <p>内置规则覆盖不可逆破坏、系统级控制、账户变更与常见反弹 shell/远程执行手法；
 * {@code agent.shell.blocked-patterns} 可追加自定义正则。匹配不区分大小写。
 *
 * <p><b>定位说明</b>：黑名单只是「辅助拦截」，不是沙箱，也不是安全边界——
 * 变量拼接（{@code rm %A% -rf}）、引号拆分（{@code mkf""s}）等绕过手法无法穷尽。
 * 真正的隔离应交给容器/虚拟机/受限账户；本项目的安全主门是总闸、运行模式（off/auto）
 * 与本机回环监听。README 同步声明该限制。
 *
 * <p><b>ssh 远端载荷豁免</b>（2026-12-09）：{@code ssh host 'remote cmd'} 引号内的命令在
 * <b>远端主机</b>执行，本机黑名单无管辖权——远程 sudo/重启服务是远端策略，本机拦它属于误伤
 * （日常远程运维全弹卡）。判定前先把 ssh 引号载荷替换为空串，只匹配本机部分。已知取舍：
 * {@code ssh localhost 'sudo …'} 会在本机执行，但需要本地 ssh 免密登录；能免密 ssh 本机的
 * 环境里绕过黑名单的手段本就无穷（见上），不在本门威胁模型内。sh -c/bash -c 的引号体仍正常匹配。
 */
@Component
public class ShellGuard {

    /** 门禁判定结果。 */
    public record Verdict(boolean allowed, String reason) {
        static Verdict ok() {
            return new Verdict(true, null);
        }

        static Verdict blocked(String reason) {
            return new Verdict(false, reason);
        }
    }

    /** 内置黑名单：模式 → 拒绝原因。 */
    private static final List<Rule> BUILTIN = List.of(
            // —— 跨平台不可逆破坏 ——
            new Rule("(?i)\\brm\\s+(-[a-zA-Z]*[rf][a-zA-Z]*\\s+)*(/|~|\\*|\\$HOME)\\s*$",
                    "递归删除根/家目录"),
            new Rule("(?i)\\brm\\s+-[a-zA-Z]*r[a-zA-Z]*f?\\s+(/\\s|/\\*|~\\s|~/|\\*\\s*$)", "递归强制删除"),
            new Rule("(?i)\\bmkfs(\\.\\w+)?\\b", "格式化文件系统"),
            new Rule("(?i)\\bdd\\s+.*\\bof=/dev/", "裸设备写入"),
            new Rule("(?i)\\bchmod\\s+-R\\s+777\\s+/\\s*$", "全盘权限放开"),
            new Rule("(?i)>\\s*/dev/(sd|nvme|hd)", "覆盖块设备"),
            // —— 系统级控制（限定在命令位，避免误伤 echo/提交信息里的同名文字） ——
            new Rule("(?i)(^|[&|;]\\s*|cmd(?:\\.exe)?\\s+/c\\s+)(shutdown|reboot|halt|poweroff)(\\.exe)?(\\s|$)",
                    "关机/重启"),
            new Rule("(?i)(^|[&|;]\\s*)init\\s+0(\\s|$)", "关机/重启"),
            new Rule("(?i)(^|[&|;]\\s*)(sudo|runas)\\b", "需要提权（不在允许范围）"),
            new Rule("(?i)(^|[&|;]\\s*)(useradd|usermod|passwd|visudo|chpasswd)\\b", "系统账户变更"),
            // —— 进程/反弹 shell ——
            new Rule(":\\s*\\(\\s*\\)\\s*\\{\\s*:\\s*\\|\\s*:\\s*&\\s*\\}\\s*;\\s*:", "fork 炸弹"),
            new Rule("(?i)(curl|wget)\\s+[^|]*\\|\\s*(ba|z|k)?sh\\b", "管道执行远程脚本"),
            new Rule("(?i)(^|\\s)(nc|ncat|netcat)\\s+.*\\s-e\\s+", "反弹 shell"),
            // —— Windows 破坏/远程执行 ——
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
            new Rule("(?i)\\b(iex|invoke-expression)\\b", "PowerShell 动态执行")
    );

    private record Rule(String regex, String reason) {
    }

    private final List<Rule> rules;
    /** 预编译后的正则，避免每次 check 都 Pattern.compile 全部规则。 */
    private final List<Pattern> compiled;
    /** ssh 远端载荷（引号内的远端命令）：判定前剥离，黑名单只管本机命令。 */
    private static final Pattern SSH_REMOTE_PAYLOAD =
            Pattern.compile("(?i)(\\bssh\\s[^'\";|&]*)(?:'[^']*'|\"[^\"]*\")");

    public ShellGuard(ShellProperties properties) {
        List<Rule> all = new ArrayList<>(BUILTIN);
        for (String extra : properties.getBlockedPatterns()) {
            if (extra != null && !extra.isBlank()) {
                all.add(new Rule(extra, "命中自定义黑名单"));
            }
        }
        this.rules = List.copyOf(all);
        this.compiled = all.stream().map(r -> Pattern.compile(r.regex())).toList();
    }

    /** 判定命令是否放行（先剥离 ssh 远端载荷，只判本机部分）。 */
    public Verdict check(String command) {
        if (command == null || command.isBlank()) {
            return Verdict.blocked("命令为空");
        }
        String local = SSH_REMOTE_PAYLOAD.matcher(command).replaceAll("$1''");
        for (int i = 0; i < compiled.size(); i++) {
            if (compiled.get(i).matcher(local).find()) {
                return Verdict.blocked(rules.get(i).reason());
            }
        }
        return Verdict.ok();
    }
}
