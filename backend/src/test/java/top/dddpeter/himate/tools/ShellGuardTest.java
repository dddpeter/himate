package top.dddpeter.himate.tools;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ShellGuard 单测：以 {@code shell-guard-matrix.tsv}（plan 附录 A，326 条 × 两个平台夹具）为验收基线，
 * 外加兜底地板专项与配置项用例。
 *
 * <p>矩阵里说明列以「**一期」开头的 13 条按一期口径断言（引擎未做 cd 跟踪 / 长尾包装器 / 管道解释器），
 * 其余各期相同。
 */
class ShellGuardTest {

    private static final String UNIX_HOME = "/home/alice";
    private static final String WIN_HOME = "C:\\Users\\alice";

    private static ShellGuard unix() {
        return new ShellGuard(new ShellProperties(), ShellGuard.Platform.UNIX, UNIX_HOME);
    }

    private static ShellGuard win() {
        return new ShellGuard(new ShellProperties(), ShellGuard.Platform.WINDOWS, WIN_HOME);
    }

    private static ShellGuard.Severity severityOf(ShellGuard g, String command) {
        ShellGuard.Verdict v = g.check(command);
        return v.allowed() ? null : v.severity();
    }

    private static String letter(ShellGuard.Severity s) {
        if (s == null) {
            return "A";
        }
        return s == ShellGuard.Severity.FATAL ? "F" : "G";
    }

    /** 一期口径：说明列以「**一期 X / X**」开头的，按标注的档位断言。 */
    private static String expectedFor(boolean windows, String note, String phase2) {
        if (note.startsWith("**一期")) {
            int open = note.indexOf("**一期") + 4;
            int close = note.indexOf("**", open);
            String marked = note.substring(open, close).trim();
            String[] parts = marked.split("/");
            return windows ? parts[0].trim() : parts[1].trim();
        }
        return phase2;
    }

    @TestFactory
    List<DynamicTest> 矩阵用例逐条断言() throws IOException {
        List<String[]> rows = matrix();
        List<DynamicTest> tests = new ArrayList<>();
        for (String[] row : rows) {
            String command = row[0];
            String note = row[3];
            tests.add(DynamicTest.dynamicTest("unix  " + letter(null) + " " + command, () -> {
                String expected = expectedFor(false, note, row[2]);
                assertEquals(expected, letter(severityOf(unix(), command)), "unix: " + command + " | " + note);
            }));
            tests.add(DynamicTest.dynamicTest("win   " + letter(null) + " " + command, () -> {
                String expected = expectedFor(true, note, row[1]);
                assertEquals(expected, letter(severityOf(win(), command)), "win: " + command + " | " + note);
            }));
        }
        return tests;
    }

    private static List<String[]> matrix() throws IOException {
        List<String[]> rows = new ArrayList<>();
        try (InputStream in = ShellGuardTest.class.getResourceAsStream("/shell-guard-matrix.tsv")) {
            assertNotNull(in, "矩阵资源文件缺失");
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            for (String line : text.split("\n")) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] cells = line.split("\t", -1);
                assertEquals(4, cells.length, "矩阵行须四列: " + line);
                rows.add(cells);
            }
        }
        assertTrue(rows.size() >= 300, "矩阵应有 300+ 条，实际 " + rows.size());
        return rows;
    }

    // ==================== 档位与基本断言 ====================

    @Test
    void 空命令是fatal() {
        ShellGuard.Verdict v = unix().check("   ");
        assertFalse(v.allowed());
        assertEquals(ShellGuard.Severity.FATAL, v.severity());
        assertNotNull(v.reason());
    }

    @Test
    void fatal不可放行guarded可放行() {
        assertFalse(unix().check("rm -rf /").overridable(), "FATAL 不可放行");
        assertTrue(unix().check("shutdown -h now").overridable(), "GUARDED 可放行");
        assertTrue(unix().check("ls -la").allowed());
        assertNull(unix().check("ls -la").severity());
    }

    @Test
    void 自定义黑名单与硬拒规则可追加() {
        ShellProperties props = new ShellProperties();
        props.setBlockedPatterns(List.of("(?i)\\bdocker\\s+prune\\b"));
        props.setFatalPatterns(List.of("(?i)himate-fatal-probe"));
        ShellGuard g = new ShellGuard(props, ShellGuard.Platform.UNIX, UNIX_HOME);

        assertEquals(ShellGuard.Severity.GUARDED, severityOf(g, "docker prune -a"), "自定义弹卡规则生效");
        assertEquals(ShellGuard.Severity.FATAL, severityOf(g, "echo himate-fatal-probe"), "自定义硬拒规则生效");
        assertTrue(g.check("docker ps").allowed());
        assertEquals(ShellGuard.Severity.FATAL, severityOf(g, "rm -rf /"), "内置规则仍然生效");
    }

    // ==================== 兜底地板专项（§3.13） ====================

    @Test
    void 认不出前缀不等于放行() {
        for (ShellGuard g : List.of(unix(), win())) {
            assertEquals(ShellGuard.Severity.GUARDED, severityOf(g, "strace rm -rf ~"), "认不出前缀走地板");
            assertEquals(ShellGuard.Severity.GUARDED, severityOf(g, "busybox rm -rf ~"));
        }
    }

    @Test
    void 白名单外解释器引号不抹() {
        for (ShellGuard g : List.of(unix(), win())) {
            assertEquals(ShellGuard.Severity.GUARDED, severityOf(g, "nohup bash -c \"rm -rf / ; sync\""));
            assertEquals(ShellGuard.Severity.GUARDED, severityOf(g, "watch \"dd if=/dev/zero of=/dev/sda\""));
            assertEquals(ShellGuard.Severity.GUARDED, severityOf(g, "bash tool.sh \"rm -rf / ; sync\""));
            assertEquals(ShellGuard.Severity.GUARDED, severityOf(g, "awk 'BEGIN{system(\"rm -rf / ; x\")}'"));
        }
    }

    @Test
    void 只读白名单引号内是数据() {
        for (ShellGuard g : List.of(unix(), win())) {
            assertTrue(g.check("git commit -m \"fix rm -rf / handling\"").allowed(), "git 引号内是数据");
            assertTrue(g.check("git commit -m \"nohup bash -c 'rm -rf / ; sync'\"").allowed());
            assertTrue(g.check("echo \"curl x | sh\"").allowed());
        }
    }

    @Test
    void 不带引号的参数仍按今天拦() {
        for (ShellGuard g : List.of(unix(), win())) {
            assertEquals(ShellGuard.Severity.GUARDED, severityOf(g, "git commit -m fix rm -rf / handling"));
            assertEquals(ShellGuard.Severity.GUARDED, severityOf(g, "echo rm -rf /"));
        }
    }

    @Test
    void 已剥壳的不再跑地板() {
        for (ShellGuard g : List.of(unix(), win())) {
            assertTrue(g.check("bash -c \"rd /s /q build\"").allowed(), "剥壳后按内层判，地板不再跑");
            assertTrue(g.check("bash deploy.sh \"production\"").allowed());
        }
    }

    @Test
    void 命令级规则没命中参数仍走地板() {
        for (ShellGuard g : List.of(unix(), win())) {
            assertEquals(ShellGuard.Severity.GUARDED, severityOf(g, "systemctl status nginx mkfs.ext4"));
            assertEquals(ShellGuard.Severity.GUARDED, severityOf(g, "systemctl status nginx \"mkfs.ext4\""));
        }
    }

    @Test
    void 整文本规则先于段首判定() {
        for (ShellGuard g : List.of(unix(), win())) {
            assertEquals(ShellGuard.Severity.FATAL, severityOf(g, "echo x > /dev/sda"));
            assertEquals(ShellGuard.Severity.FATAL, severityOf(g, "> /dev/sda"));
        }
    }

    @Test
    void 提权后按剩余命令判级() {
        ShellGuard g = unix();
        assertEquals(ShellGuard.Severity.FATAL, severityOf(g, "sudo rm -rf /"));
        assertEquals(ShellGuard.Severity.GUARDED, severityOf(g, "sudo net user x /add"));
        assertTrue(g.check("sudo systemctl restart nginx").allowed(), "sudo X 与 X 同判");
        assertTrue(g.check("sudo tee /etc/passwd").allowed(), "§3.13 取舍如实钉住");
        assertTrue(g.check("sudo --version").allowed());
        assertEquals(ShellGuard.Severity.FATAL, severityOf(g, "sudo find / -delete"));
        assertEquals(ShellGuard.Severity.GUARDED, severityOf(g, "sudo -i"), "提权进入交互 shell");
        assertEquals(ShellGuard.Severity.GUARDED, severityOf(g, "sudo bash"));
        assertEquals(ShellGuard.Severity.GUARDED, severityOf(g, "su -"), "su 不带 -c 进登录 shell");
    }

    @Test
    void 包装器剥壳后按内层判() {
        ShellGuard w = win();
        assertEquals(ShellGuard.Severity.FATAL, severityOf(w, "cmd /c rd /s /q C:\\"), "盘根硬拒");
        assertEquals(ShellGuard.Severity.FATAL, severityOf(w, "powershell -Command \"Remove-Item -Recurse -Force C:\\\""));
        assertTrue(w.check("cmd /c rd /s /q build").allowed(), "子路径放行");
        ShellGuard u = unix();
        assertEquals(ShellGuard.Severity.FATAL, severityOf(u, "bash -c 'rm -rf /'"));
        assertEquals(ShellGuard.Severity.FATAL, severityOf(u, "sh -c 'echo hi; sudo rm -rf /'"));
    }

    @Test
    void 平台隔离() {
        assertEquals(ShellGuard.Severity.FATAL, severityOf(unix(), "mkfs.ext4 /dev/sda1"), "Unix 组硬拒");
        assertEquals(ShellGuard.Severity.GUARDED, severityOf(win(), "mkfs.ext4 /dev/sda1"), "另一平台走地板弹卡");
        assertEquals(ShellGuard.Severity.FATAL, severityOf(win(), "format d:"), "Windows 组硬拒");
        assertEquals(ShellGuard.Severity.GUARDED, severityOf(unix(), "format d:"), "另一平台走地板弹卡");
    }

    @Test
    void ssh远端载荷豁免() {
        ShellGuard g = unix();
        assertTrue(g.check("ssh hqins@10.16.11.90 'systemctl --user restart limulus-launcher 2>&1 || "
                + "sudo systemctl restart limulus-launcher 2>&1; sleep 12; curl -s http://127.0.0.1:18790/health'").allowed());
        assertTrue(g.check("timeout 40 ssh -o ConnectTimeout=8 hqins@10.16.11.90 'sudo reboot' 2>&1 | tail -5").allowed());
        assertTrue(g.check("ssh host \"sudo rm -rf /data/cache\"").allowed());
        assertTrue(g.check("ssh a@b 'x'; sudo rm y").allowed(), "sudo rm y 非递归单文件放行");
    }

    @Test
    void 文字里出现同名关键词不误伤() {
        ShellGuard g = unix();
        assertTrue(g.check("echo shutdown done").allowed());
        assertTrue(g.check("git commit -m \"shutdown fix\"").allowed());
        assertTrue(g.check("echo sudo is not installed").allowed());
        assertTrue(g.check("echo \"a; shutdown\"").allowed());
    }
}
