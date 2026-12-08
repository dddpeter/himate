package top.dddpeter.himate.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import top.dddpeter.himate.runtime.AutoStartService.Status;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AutoStartService 单测：壳 exe 三平台布局定位、Linux .desktop / macOS plist 条目
 * 内容与落盘、状态判定（存在/路径漂移）、开发环境 unsupported、
 * Windows 注册表真读写删 roundtrip（非 Windows 门控跳过）。
 *
 * <p>文件分支通过覆写 {@code isWindows/isMac} 在任意 OS 上模拟目标平台。
 */
class AutoStartServiceTest {

    @TempDir
    Path tempDir;

    /** 模拟非 Windows 平台的文件分支服务：appHome=根目录（内含壳二进制 himate）。 */
    private AutoStartService fileService(boolean mac, Path fakeRoot) throws Exception {
        Files.createDirectories(fakeRoot);
        Files.createFile(fakeRoot.resolve("himate"));
        return new AutoStartService() {
            @Override
            protected boolean isWindows() {
                return false;
            }

            @Override
            protected boolean isMac() {
                return mac;
            }

            @Override
            protected Path appHome() {
                return fakeRoot;
            }
        };
    }

    // ==================== exe 定位（纯函数，任意 OS 上跑全部分支） ====================

    @Test
    void Windows平铺布局定位到根目录exe() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("app").resolve("resources"));
        Path exe = Files.createFile(root.getParent().resolve("himate.exe"));
        assertEquals(exe, AutoStartService.resolveExe(root, true, false));
    }

    @Test
    void Linux平铺布局定位到根目录二进制() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("opt").resolve("HiMate").resolve("resources"));
        Path exe = Files.createFile(root.getParent().resolve("himate"));
        assertEquals(exe, AutoStartService.resolveExe(root, false, false));
    }

    @Test
    void macOSBundle布局定位到ContentsMacOS() throws Exception {
        Path res = Files.createDirectories(tempDir.resolve("HiMate.app").resolve("Contents").resolve("Resources"));
        Path exe = Files.createFile(
                Files.createDirectories(tempDir.resolve("HiMate.app").resolve("Contents").resolve("MacOS"))
                        .resolve("himate"));
        assertEquals(exe, AutoStartService.resolveExe(res, false, true));
    }

    @Test
    void 找不到exe返回null() {
        assertNull(AutoStartService.resolveExe(tempDir, true, false));
    }

    @Test
    void Linux安装根落空时兜底到标准bin目录() throws Exception {
        // deb 布局：安装根 /usr/lib/HiMate/resources 无 exe，壳在 /usr/bin
        Path root = Files.createDirectories(tempDir.resolve("usr").resolve("lib").resolve("HiMate").resolve("resources"));
        Path binDir = Files.createDirectories(tempDir.resolve("usr").resolve("bin"));
        Path exe = Files.createFile(binDir.resolve("himate"));
        assertEquals(exe, AutoStartService.resolveExe(root, false, false,
                List.of(binDir.toString())));
    }

    @Test
    void Linux兜底目录也落空时返回null() {
        assertNull(AutoStartService.resolveExe(tempDir, false, false,
                List.of(tempDir.resolve("nope").toString())));
    }

    @Test
    void 开发环境无exe时状态unsupported且开启被拒() {
        AutoStartService svc = new AutoStartService() {
            @Override
            protected Path appHome() {
                return tempDir; // 空目录 = 开发布局
            }
            @Override
            protected List<String> binFallbacks() {
                return List.of(tempDir.resolve("no-bin").toString()); // 隔离真机 /usr/bin/himate
            }
        };
        Status s = svc.status(tempDir, AutoStartService.RUN_VALUE_NAME);
        assertFalse(s.supported());
        assertFalse(s.enabled());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.setEnabled(true, tempDir, AutoStartService.RUN_VALUE_NAME));
        assertTrue(e.getMessage().contains("仅桌面安装版"));
    }

    // ==================== Linux .desktop 条目 ====================

    @Test
    void desktop条目内容含引号路径与静默参数() throws Exception {
        Path exe = tempDir.resolve("opt/HiMate/himate");
        String content = AutoStartService.desktopEntryContent(exe);
        assertTrue(content.startsWith("[Desktop Entry]"));
        assertTrue(content.contains("Exec=\"" + exe + "\" " + AutoStartService.LAUNCH_ARG));
        assertTrue(content.contains("X-GNOME-Autostart-enabled=true"));
        // 含空格路径同样保持引号包裹
        Path spaced = tempDir.resolve("My Apps/himate");
        assertTrue(AutoStartService.desktopEntryContent(spaced).contains("Exec=\"" + spaced + "\""));
    }

    @Test
    void Linux条目写入后状态启用_删除后未启用() throws Exception {
        Path home = tempDir.resolve("home");
        Path fakeRoot = tempDir.resolve("root");
        AutoStartService svc = fileService(false, fakeRoot);
        Path entry = AutoStartService.linuxEntryFile(home);
        assertFalse(Files.exists(entry));

        svc.setEnabled(true, home, "x");
        assertTrue(Files.isRegularFile(entry));
        assertTrue(Files.readString(entry).contains("Exec="));
        assertTrue(svc.status(home, "x").enabled());

        svc.setEnabled(false, home, "x");
        assertFalse(Files.exists(entry));
        assertFalse(svc.status(home, "x").enabled());
    }

    @Test
    void Linux条目路径漂移视为未启用_重开自愈() throws Exception {
        Path home = tempDir.resolve("home");
        Path fakeRoot = tempDir.resolve("root");
        AutoStartService svc = fileService(false, fakeRoot);
        svc.setEnabled(true, home, "x");
        // 条目指向 fakeRoot/himate；换一个视角 exe（重定位到新布局）→ 不匹配
        Path driftRoot = tempDir.resolve("drift-root");
        Files.createDirectories(driftRoot);
        Path driftExe = Files.createFile(driftRoot.resolve("himate"));
        assertFalse(AutoStartService.entryMatches(AutoStartService.linuxEntryFile(home), driftExe));
        // 按新 exe 重写（模拟换目录重装后再次开启）
        AutoStartService.writeEntryFile(AutoStartService.linuxEntryFile(home), driftExe);
        assertTrue(AutoStartService.entryMatches(AutoStartService.linuxEntryFile(home), driftExe));
    }

    @Test
    void XDG环境变量优先生效() {
        String xdg = System.getenv("XDG_CONFIG_HOME");
        Path entry = AutoStartService.linuxEntryFile(tempDir);
        if (xdg == null || xdg.isBlank()) {
            assertTrue(entry.startsWith(tempDir.resolve(".config")));
        } else {
            assertTrue(entry.startsWith(Path.of(xdg)));
        }
        assertEquals(AutoStartService.LINUX_ENTRY_NAME, entry.getFileName().toString());
    }

    // ==================== macOS plist 条目 ====================

    @Test
    void plist条目可解析且字段正确() throws Exception {
        Path exe = tempDir.resolve("Applications/HiMate.app/Contents/MacOS/himate");
        String xml = AutoStartService.plistContent(exe);
        Document doc = parse(xml);
        assertEquals("top.dddpeter.himate", labelOf(doc));
        List<String> values = stringValues(doc);
        assertTrue(values.contains(exe.toString()));
        assertTrue(values.contains(AutoStartService.LAUNCH_ARG));
        NodeList keys = doc.getElementsByTagName("key");
        List<String> names = new ArrayList<>();
        for (int i = 0; i < keys.getLength(); i++) {
            names.add(keys.item(i).getTextContent());
        }
        assertTrue(names.contains("Label"));
        assertTrue(names.contains("ProgramArguments"));
        assertTrue(names.contains("RunAtLoad"));
    }

    @Test
    void macOS条目写入后状态启用_删除后未启用() throws Exception {
        Path home = tempDir.resolve("home");
        AutoStartService svc = fileService(true, tempDir.resolve("root"));
        Path entry = AutoStartService.macEntryFile(home);
        assertFalse(Files.exists(entry));

        svc.setEnabled(true, home, "x");
        assertTrue(Files.isRegularFile(entry));
        assertTrue(svc.status(home, "x").enabled());

        svc.setEnabled(false, home, "x");
        assertFalse(Files.exists(entry));
        assertFalse(svc.status(home, "x").enabled());
    }

    @Test
    void plist路径含xml特殊字符被转义且仍可解析() throws Exception {
        // & 是真实路径里会出现的 XML 特殊字符（< > 在 Windows 路径非法，无法构造 Path）
        Path exe = tempDir.resolve("a&b-himate");
        String xml = AutoStartService.plistContent(exe);
        assertTrue(xml.contains("a&amp;b-himate"));
        parse(xml);
    }

    // ==================== Windows 注册表 roundtrip（真实 reg） ====================

    private static final String TEST_VALUE = "HiMateSelfTest";

    @Test
    void WindowsRun键数据以反斜杠转义引号() {
        Path exe = Path.of("C:\\test space\\himate.exe");
        String data = AutoStartService.windowsRunValueData(exe);
        // 含空格路径必须引号包裹；引号以 \" 形态穿透 Java→MSVCRT→reg 两层解析
        assertTrue(data.startsWith("\\\""));
        assertTrue(data.endsWith("\\\" --minimized"));
        assertTrue(data.contains(exe.toString()));
        assertEquals("\\\"C:\\test space\\himate.exe\\\" --minimized", data);
    }

    @Test
    void Windows注册表真读写删roundtrip() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(isWindowsMachine(), "仅 Windows 上运行");
        Path fakeRoot = tempDir.resolve("app").resolve("resources");
        Files.createDirectories(fakeRoot);
        Files.createFile(fakeRoot.getParent().resolve("himate.exe"));
        // 覆写 appHome 指向伪造布局；值名用独立测试名防误伤真实条目
        AutoStartService svc = new AutoStartService() {
            @Override
            protected Path appHome() {
                return fakeRoot;
            }
        };
        try {
            svc.setEnabled(true, tempDir, TEST_VALUE);
            Status s = svc.status(tempDir, TEST_VALUE);
            assertTrue(s.supported());
            assertTrue(s.enabled(), "写入后状态应为已启用");
            assertNotNull(s.exePath());

            // 开启态重复开 = 幂等重写，仍启用
            svc.setEnabled(true, tempDir, TEST_VALUE);
            assertTrue(svc.status(tempDir, TEST_VALUE).enabled());

            svc.setEnabled(false, tempDir, TEST_VALUE);
            assertFalse(svc.status(tempDir, TEST_VALUE).enabled());
            // 重复关 = 幂等
            svc.setEnabled(false, tempDir, TEST_VALUE);
            assertFalse(svc.status(tempDir, TEST_VALUE).enabled());
        } finally {
            try {
                svc.setEnabled(false, tempDir, TEST_VALUE);
            } catch (Exception ignored) {
                // 清理兜底
            }
        }
    }

    @Test
    void Windows注册表路径漂移视为未启用() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(isWindowsMachine(), "仅 Windows 上运行");
        Path fakeRoot = tempDir.resolve("app2").resolve("resources");
        Files.createDirectories(fakeRoot);
        Files.createFile(fakeRoot.getParent().resolve("himate.exe"));
        Path otherRoot = tempDir.resolve("elsewhere").resolve("resources");
        Files.createDirectories(otherRoot);
        Files.createFile(otherRoot.getParent().resolve("himate.exe"));
        AutoStartService statusView = new AutoStartService() {
            @Override
            protected Path appHome() {
                return otherRoot; // 状态查询视角指向另一布局
            }
        };
        AutoStartService writer = new AutoStartService() {
            @Override
            protected Path appHome() {
                return fakeRoot;
            }
        };
        try {
            writer.setEnabled(true, tempDir, TEST_VALUE);
            // 条目在，但 status 视角的 exe 与条目不一致 → 未启用
            Status s = statusView.status(tempDir, TEST_VALUE);
            assertTrue(s.supported());
            assertFalse(s.enabled());
        } finally {
            try {
                writer.setEnabled(false, tempDir, TEST_VALUE);
            } catch (Exception ignored) {
                // 清理兜底
            }
        }
    }

    // ==================== 小工具 ====================

    private static boolean isWindowsMachine() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private static Document parse(String xml) throws Exception {
        return DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    private static String labelOf(Document doc) {
        NodeList nodes = doc.getElementsByTagName("key");
        for (int i = 0; i < nodes.getLength(); i++) {
            Node key = nodes.item(i);
            if ("Label".equals(key.getTextContent()) && key.getNextSibling() != null) {
                return key.getNextSibling().getTextContent();
            }
        }
        return "";
    }

    private static List<String> stringValues(Document doc) {
        NodeList strings = doc.getElementsByTagName("string");
        List<String> values = new ArrayList<>();
        for (int i = 0; i < strings.getLength(); i++) {
            values.add(strings.item(i).getTextContent());
        }
        return values;
    }
}
