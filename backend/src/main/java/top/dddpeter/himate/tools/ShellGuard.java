package top.dddpeter.himate.tools;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 命令黑名单门（第三层安全门）。
 *
 * <p>内置规则覆盖不可逆破坏、系统级控制与常见反弹 shell 手法；{@code agent.shell.blocked-patterns}
 * 可追加自定义正则。匹配不区分大小写。这里只做"一眼就能判定"的拦截，
 * 真正的隔离应交给容器/沙箱（README 已声明限制）。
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
            new Rule("(?i)\\brm\\s+(-[a-zA-Z]*[rf][a-zA-Z]*\\s+)*(/|~|\\*|\\$HOME)\\s*$",
                    "递归删除根/家目录"),
            new Rule("(?i)\\brm\\s+-[a-zA-Z]*r[a-zA-Z]*f?\\s+(/\\s|/\\*|~\\s|~/|\\*\\s*$)", "递归强制删除"),
            new Rule("(?i)\\bmkfs(\\.\\w+)?\\b", "格式化文件系统"),
            new Rule("(?i)\\bdd\\s+.*\\bof=/dev/", "裸设备写入"),
            new Rule("(?i)\\b(shutdown|reboot|halt|poweroff|init\\s+0)\\b", "关机/重启"),
            new Rule(":\\s*\\(\\s*\\)\\s*\\{\\s*:\\s*\\|\\s*:\\s*&\\s*\\}\\s*;\\s*:", "fork 炸弹"),
            new Rule("(?i)(curl|wget)\\s+[^|]*\\|\\s*(ba|z|k)?sh\\b", "管道执行远程脚本"),
            new Rule("(?i)(^|\\s)(nc|ncat|netcat)\\s+.*\\s-e\\s+", "反弹 shell"),
            new Rule("(?i)\\bchmod\\s+-R\\s+777\\s+/\\s*$", "全盘权限放开"),
            new Rule("(?i)>\\s*/dev/(sd|nvme|hd)", "覆盖块设备"),
            new Rule("(?i)\\b(useradd|usermod|passwd|visudo)\\b", "系统账户变更"),
            new Rule("(?i)\\bsudo\\b", "需要提权（不在允许范围）")
    );

    private record Rule(String regex, String reason) {
    }

    private final List<Rule> rules;

    public ShellGuard(ShellProperties properties) {
        List<Rule> all = new ArrayList<>(BUILTIN);
        for (String extra : properties.getBlockedPatterns()) {
            if (extra != null && !extra.isBlank()) {
                all.add(new Rule(extra, "命中自定义黑名单"));
            }
        }
        this.rules = List.copyOf(all);
    }

    /** 判定命令是否放行。 */
    public Verdict check(String command) {
        if (command == null || command.isBlank()) {
            return Verdict.blocked("命令为空");
        }
        for (Rule rule : rules) {
            if (Pattern.compile(rule.regex()).matcher(command).find()) {
                return Verdict.blocked(rule.reason());
            }
        }
        return Verdict.ok();
    }
}
