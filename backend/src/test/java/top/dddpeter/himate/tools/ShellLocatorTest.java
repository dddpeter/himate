package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ShellLocator 单测（纯逻辑，不起真进程）：Windows shell 优先级探测 bash→PowerShell→cmd、
 * WSL 启动器排除、显式配置直选与不可用降级、自定义路径、argv 组装。
 *
 * <p>探测环境用假 ShellEnv（PATH/SystemRoot/已存在文件集合注入），跨平台可跑。
 */
class ShellLocatorTest {

    private static final String GIT_BASH = "C:\\Git\\usr\\bin\\bash.exe";
    private static final String PS_DEFAULT = "C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe";
    private static final String PS_PATH = "D:\\ps\\powershell.exe";

    /** 假环境：windows + PATH + SystemRoot + 已存在的可执行文件集合。 */
    private ShellLocator.ShellEnv env(boolean windows, String pathVar, String systemRoot, String... files) {
        Set<String> existing = Set.of(files);
        return new ShellLocator.ShellEnv() {
            @Override
            public boolean windows() {
                return windows;
            }

            @Override
            public String pathVar() {
                return pathVar;
            }

            @Override
            public String systemRoot() {
                return systemRoot;
            }

            @Override
            public boolean isRegularFile(String path) {
                return existing.contains(path);
            }
        };
    }

    // ==================== 平台分流 ====================

    @Test
    void 非Windows恒用sh与配置无关() {
        assertEquals(new ShellLocator.ResolvedShell("sh", null),
                ShellLocator.resolve("powershell", env(false, "C:\\anything", "C:\\Windows")));
        assertEquals(new ShellLocator.ResolvedShell("sh", null),
                ShellLocator.resolve("cmd", env(false, "", "")));
    }

    // ==================== auto 探测 ====================

    @Test
    void auto优先PATH里的bash() {
        assertEquals(new ShellLocator.ResolvedShell("bash", GIT_BASH),
                ShellLocator.resolve("auto", env(true, "C:\\Git\\usr\\bin;C:\\Windows",
                        "C:\\Windows", GIT_BASH)));
    }

    @Test
    void auto跳过System32的WSL启动器并降级powershell() {
        // System32\bash.exe 是 WSL 启动器（Linux 世界视图），必须排除；
        // PATH 里无 powershell → 用系统默认安装路径
        assertEquals(new ShellLocator.ResolvedShell("powershell", PS_DEFAULT),
                ShellLocator.resolve("auto", env(true, "C:\\Windows\\System32;C:\\Windows",
                        "C:\\Windows", "C:\\Windows\\System32\\bash.exe", PS_DEFAULT)));
    }

    @Test
    void auto时powershell优先取PATH命中() {
        assertEquals(new ShellLocator.ResolvedShell("powershell", PS_PATH),
                ShellLocator.resolve("auto", env(true, "D:\\ps",
                        "C:\\Windows", PS_PATH, PS_DEFAULT)));
    }

    @Test
    void auto无bash无powershell兜底cmd() {
        assertEquals(new ShellLocator.ResolvedShell("cmd", null),
                ShellLocator.resolve("auto", env(true, "C:\\somewhere", "C:\\Windows")));
    }

    @Test
    void auto空PATH兜底cmd() {
        assertEquals(new ShellLocator.ResolvedShell("cmd", null),
                ShellLocator.resolve("auto", env(true, "", "C:\\Windows")));
    }

    @Test
    void auto时PATH目录尾随分隔符也能拼出bash() {
        assertEquals(new ShellLocator.ResolvedShell("bash", "C:\\Git\\bin\\bash.exe"),
                ShellLocator.resolve("auto", env(true, "C:\\Git\\bin\\",
                        "C:\\Windows", "C:\\Git\\bin\\bash.exe")));
    }

    // ==================== 显式配置 ====================

    @Test
    void 显式cmd直选() {
        assertEquals(new ShellLocator.ResolvedShell("cmd", null),
                ShellLocator.resolve("cmd", env(true, "C:\\Git\\usr\\bin", "C:\\Windows", GIT_BASH)));
    }

    @Test
    void 显式powershell不在PATH时用系统默认路径() {
        assertEquals(new ShellLocator.ResolvedShell("powershell", PS_DEFAULT),
                ShellLocator.resolve("powershell", env(true, "C:\\nothing", "C:\\Windows", PS_DEFAULT)));
    }

    @Test
    void 显式bash不可用按链降级() {
        // bash 缺失 → powershell 也缺失 → cmd
        assertEquals(new ShellLocator.ResolvedShell("cmd", null),
                ShellLocator.resolve("bash", env(true, "C:\\nothing", "C:\\Windows")));
        // bash 缺失 → powershell 可用
        assertEquals(new ShellLocator.ResolvedShell("powershell", PS_PATH),
                ShellLocator.resolve("bash", env(true, "D:\\ps", "C:\\Windows", PS_PATH)));
    }

    @Test
    void 显式powershell不可用降级cmd() {
        assertEquals(new ShellLocator.ResolvedShell("cmd", null),
                ShellLocator.resolve("powershell", env(true, "C:\\nothing", "C:\\Windows")));
    }

    @Test
    void 关键字大小写不敏感() {
        assertEquals(new ShellLocator.ResolvedShell("cmd", null),
                ShellLocator.resolve("CMD", env(true, "C:\\Git\\usr\\bin", "C:\\Windows", GIT_BASH)));
    }

    // ==================== 自定义路径 ====================

    @Test
    void 自定义路径存在则直选() {
        assertEquals(new ShellLocator.ResolvedShell("bash", "D:\\tools\\mybash.exe"),
                ShellLocator.resolve("D:\\tools\\mybash.exe",
                        env(true, "C:\\Git\\usr\\bin", "C:\\Windows", GIT_BASH, "D:\\tools\\mybash.exe")));
    }

    @Test
    void 自定义路径不存在按链降级() {
        assertEquals(new ShellLocator.ResolvedShell("bash", GIT_BASH),
                ShellLocator.resolve("D:\\gone\\bash.exe",
                        env(true, "C:\\Git\\usr\\bin", "C:\\Windows", GIT_BASH)));
        assertEquals(new ShellLocator.ResolvedShell("cmd", null),
                ShellLocator.resolve("D:\\gone\\bash.exe", env(true, "", "C:\\Windows")));
    }

    @Test
    void null或空配置按auto处理() {
        assertEquals(new ShellLocator.ResolvedShell("cmd", null),
                ShellLocator.resolve(null, env(true, "", "C:\\Windows")));
        assertEquals(new ShellLocator.ResolvedShell("cmd", null),
                ShellLocator.resolve("  ", env(true, "", "C:\\Windows")));
    }

    // ==================== argv 组装 ====================

    @Test
    void sh与cmd的argv形态() {
        assertArrayEquals(new String[]{"sh", "-c", "echo hi"},
                new ShellLocator.ResolvedShell("sh", null).argv("echo hi"));
        assertArrayEquals(new String[]{"cmd.exe", "/c", "echo hi"},
                new ShellLocator.ResolvedShell("cmd", null).argv("echo hi"));
    }

    @Test
    void bash的argv形态() {
        assertArrayEquals(new String[]{GIT_BASH, "-c", "echo hi"},
                new ShellLocator.ResolvedShell("bash", GIT_BASH).argv("echo hi"));
    }

    @Test
    void powershell的argv含NoProfile与UTF8输出包装() {
        String[] argv = new ShellLocator.ResolvedShell("powershell", PS_PATH).argv("echo hi");
        assertArrayEquals(new String[]{PS_PATH, "-NoProfile", "-NonInteractive", "-Command"},
                Arrays.copyOf(argv, 4));
        assertTrue(argv[4].startsWith("[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; "),
                "应带 UTF-8 输出包装（修中文乱码）: " + argv[4]);
        assertTrue(argv[4].endsWith("echo hi"), "命令应追加在包装之后: " + argv[4]);
    }

    @Test
    void display包含shell名与路径() {
        assertTrue(new ShellLocator.ResolvedShell("bash", GIT_BASH).display().contains("bash"));
        assertTrue(new ShellLocator.ResolvedShell("bash", GIT_BASH).display().contains(GIT_BASH));
        assertTrue(new ShellLocator.ResolvedShell("cmd", null).display().contains("cmd"));
    }
}
