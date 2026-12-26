package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.mock.env.MockEnvironment;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.ProjectStore;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.runtime.SubprocessEnv;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ShellTools 单测（五维度）：
 * 总闸/模式门、黑名单拦截、工作目录范围、输出截断、超时强杀、历史写库与环形修剪。
 *
 * <p>执行类用例只依赖本机 shell 的 echo/ping，避免引入外部依赖。
 */
class ShellToolsTest {

    @TempDir
    Path tempDir;

    private ShellProperties props(boolean allowed, String mode) throws Exception {
        ShellProperties p = new ShellProperties();
        p.setAllowed(allowed);
        p.setMode(mode);
        p.setCwd(tempDir.toString());
        p.setMaxTimeoutSeconds(5);
        p.setConfirmTimeoutSeconds(2);
        p.setMaxOutputBytes(1024);
        p.setHistoryLimit(3);
        return p;
    }

    private SessionMetaStore memoryStore() {
        return new SessionMetaStore(null) {
            private final java.util.Map<String, String> kv = new java.util.HashMap<>();

            @Override
            public String getConfig(String key) {
                return kv.get(key);
            }

            @Override
            public void putConfig(String key, String value) {
                kv.put(key, value);
            }
        };
    }

    /** 无项目的 ProjectStore 桩（不碰库）。 */
    private ProjectStore emptyProjects() {
        return new ProjectStore(null, new com.fasterxml.jackson.databind.ObjectMapper(), memoryStore()) {
            @Override
            public java.util.List<Path> existingDirs() {
                return java.util.List.of();
            }

            @Override
            public ProjectStore.Project projectOfSession(String sessionId) {
                return null;
            }
        };
    }


    private top.dddpeter.himate.tools.StoragePathService storagePaths() {
        return new top.dddpeter.himate.tools.StoragePathService(
                org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class),
                tempDir.resolve("storage").toString());
    }

    private ShellSettings settings(ShellProperties p) {
        return new ShellSettings(memoryStore(), emptyProjects(), p, storagePaths());
    }

    private ShellTools tools(ShellProperties p) throws Exception {
        return tools(p, settings(p));
    }

    private ShellTools tools(ShellProperties p, ShellSettings s) throws Exception {
        return new ShellTools(p, new ShellGuard(p), new ShellConfirmService(null), s,
                new ShellHistoryStore(jdbc(), p), new SubprocessEnv(), null,
                new top.dddpeter.himate.service.StopSignalRegistry());
    }

    private JdbcTemplate jdbc() throws Exception {
        SimpleDriverDataSource ds = new SimpleDriverDataSource();
        ds.setDriverClass(Class.forName("org.sqlite.JDBC").asSubclass(Driver.class));
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("himate.db").toAbsolutePath());
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return jdbc;
    }

    private static String echoCmd(String text) {
        return "echo " + text;
    }

    // ==================== 单次执行上限（2026-12-26 孤儿进程事故） ====================

    /**
     * 生效上限取运行时值（db 可配），不是 yml 死值。
     *
     * <p>外层工具预算跟着本值走——上限小于外层时，长任务会在跑完前被掐断。
     */
    @Test
    void 生效上限跟随运行时配置() throws Exception {
        ShellProperties p = new ShellProperties();
        p.setAllowed(true);
        ShellSettings s = settings(p);
        ShellTools tools = tools(p, s);
        assertEquals(120, tools.effectiveMaxTimeoutSeconds(), "默认取 yml 的 120");

        s.setMaxTimeoutSeconds(900);
        assertEquals(900, tools.effectiveMaxTimeoutSeconds(), "改配置后立即生效，无需重启");
    }

    @Test
    void 请求超时不得突破生效上限() throws Exception {
        ShellProperties p = new ShellProperties();
        p.setAllowed(true);
        ShellSettings s = settings(p);
        ShellTools tools = tools(p, s);
        s.setMaxTimeoutSeconds(30);
        assertEquals(30, tools.effectiveLimit(null), "未指定时用上限");
        assertEquals(30, tools.effectiveLimit(600), "请求值不能突破上限");
        assertEquals(10, tools.effectiveLimit(10), "请求值更小时取请求值");
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    // ==================== 环境隔离 ====================

    @Test
    void 子进程环境剔除敏感凭证且保留PATH() {
        Map<String, String> env = new SubprocessEnv().forShell(Map.of());
        assertTrue(env.keySet().stream().noneMatch(k -> {
            String u = k.toUpperCase();
            return u.contains("KEY") || u.contains("TOKEN") || u.contains("SECRET") || u.contains("PASSWORD");
        }), "敏感变量不得进子进程：" + env.keySet());
        // PATH 必须保留（大小写不敏感），否则子进程找不到命令
        assertTrue(env.keySet().stream().anyMatch(k -> k.equalsIgnoreCase("PATH")), "PATH 应保留");
    }

    @Test
    void 子进程环境显式覆盖不被凭证过滤且优先() {
        SubprocessEnv envService = new SubprocessEnv();
        Map<String, String> env = envService.forShell(Map.of("MY_API_KEY", "explicit-value"));
        assertEquals("explicit-value", env.get("MY_API_KEY"), "显式覆盖是用户意图，不参与凭证过滤");
    }

    // ==================== 门禁 ====================

    @Test
    void 总闸关闭时拒绝执行() throws Exception {
        ShellTools t = tools(props(false, "auto"));
        assertFalse(t.enabled(), "总闸关闭时 enabled=false");
        assertTrue(t.executeCommand("echo hi", 1).contains("未开启"));
    }

    @Test
    void 模式off时拒绝执行() throws Exception {
        ShellTools t = tools(props(true, "off"));
        assertTrue(t.enabled());
        assertTrue(t.executeCommand("echo hi", 1).contains("关闭状态"));
    }

    @Test
    void 总闸关闭与off拒绝也要留痕history() throws Exception {
        // 审计视角：拒绝只有命令没有结果条目，会被误读成"执行过但丢了输出"
        ShellHistoryStore history = new ShellHistoryStore(jdbc(), props(false, "auto"));
        ShellTools closed = new ShellTools(props(false, "auto"), new ShellGuard(props(false, "auto")),
                new ShellConfirmService(null), settings(props(false, "auto")), history, new SubprocessEnv(), null,
                new top.dddpeter.himate.service.StopSignalRegistry());
        ShellProperties offProps = props(true, "off");
        ShellTools off = new ShellTools(offProps, new ShellGuard(offProps),
                new ShellConfirmService(null), settings(offProps), history, new SubprocessEnv(), null,
                new top.dddpeter.himate.service.StopSignalRegistry());

        assertTrue(closed.executeCommand("echo hi", 1).contains("未开启"));
        assertTrue(off.executeCommand("echo hi", 1).contains("关闭状态"));

        var items = history.recent(10);
        assertEquals(2, items.size(), "两次拒绝都应留痕: " + items);
        assertTrue(items.stream().anyMatch(m -> String.valueOf(m.get("summary")).contains("未开启")));
        assertTrue(items.stream().anyMatch(m -> String.valueOf(m.get("summary")).contains("总闸关闭")));
    }

    // ==================== 危险命令人工确认（黑名单命中唯一确认面） ====================

    @Test
    void 危险命令无会话时保持硬拒() throws Exception {
        // 同步重载等内部调用（memoryId=null）没人能回执确认卡，维持硬拒不开口子
        ShellTools t = tools(props(true, "auto"));
        String out = t.executeCommand("rm -rf /", 1);
        assertTrue(out.contains("安全策略拒绝"), "无会话危险命令应硬拒: " + out);
    }

    @Test
    void 危险命令有会话时未回执按拒绝处理() throws Exception {
        // 带会话：登记确认后没人回执，props 里 2s 超时 → 按拒绝返回，命令不执行
        ShellProperties p = props(true, "auto");
        p.setBlockedPatterns(List.of("(?i)himate-guard-probe"));
        ShellTools t = tools(p);
        String out = t.executeCommand("echo himate-guard-probe", 5, null, "sess-timeout");
        assertTrue(out.contains("用户未确认"), "未回执应按拒绝处理: " + out);
        assertFalse(out.contains("exitCode"), "未确认不应真的执行");
        var items = new ShellHistoryStore(jdbc(), p).recent(10);
        assertTrue(items.stream().anyMatch(m -> String.valueOf(m.get("summary")).contains("危险命令未确认")),
                "未确认要留痕: " + items);
    }

    @Test
    void 危险命令确认后执行并留痕() throws Exception {
        ShellProperties p = props(true, "auto");
        p.setBlockedPatterns(List.of("(?i)himate-guard-probe"));
        ShellConfirmService confirmService = new ShellConfirmService(null);
        ShellTools t = new ShellTools(p, new ShellGuard(p), confirmService, settings(p),
                new ShellHistoryStore(jdbc(), p), new SubprocessEnv(), null,
                new top.dddpeter.himate.service.StopSignalRegistry());
        java.util.concurrent.Future<String> fut = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> t.executeCommand("echo himate-guard-probe", 8, null, "sess-approve"));
        String id = null;
        for (int i = 0; i < 60 && id == null; i++) {
            var pend = confirmService.pending();
            if (!pend.isEmpty()) {
                id = String.valueOf(pend.get(0).get("id"));
            } else {
                Thread.sleep(50);
            }
        }
        org.junit.jupiter.api.Assertions.assertNotNull(id, "应登记待确认项");
        assertTrue(confirmService.settle(id, true), "回执允许应成功");
        String out = fut.get(15, java.util.concurrent.TimeUnit.SECONDS);
        assertTrue(out.contains("exitCode: "), "确认后应真实执行（拿到退出码）: " + out);
        assertTrue(out.contains("shell: "), "确认后应真实执行: " + out);
        var items = new ShellHistoryStore(jdbc(), p).recent(10);
        assertTrue(items.stream().anyMatch(m -> String.valueOf(m.get("summary")).contains("危险命令经用户确认执行")),
                "确认放行要留痕: " + items);
    }

    @Test
    void 危险命令用户显式拒绝后不执行并留痕() throws Exception {
        // 主 UX 路径（点「拒绝」而非等超时）：settle(false) → await false → 拒绝文案 + 留痕 + 未执行
        ShellProperties p = props(true, "auto");
        p.setBlockedPatterns(List.of("(?i)himate-guard-probe"));
        ShellConfirmService confirmService = new ShellConfirmService(null);
        ShellTools t = new ShellTools(p, new ShellGuard(p), confirmService, settings(p),
                new ShellHistoryStore(jdbc(), p), new SubprocessEnv(), null,
                new top.dddpeter.himate.service.StopSignalRegistry());
        java.util.concurrent.Future<String> fut = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> t.executeCommand("echo himate-guard-probe", 8, null, "sess-deny"));
        String id = null;
        for (int i = 0; i < 60 && id == null; i++) {
            var pend = confirmService.pending();
            if (!pend.isEmpty()) {
                id = String.valueOf(pend.get(0).get("id"));
            } else {
                Thread.sleep(50);
            }
        }
        org.junit.jupiter.api.Assertions.assertNotNull(id, "应登记待确认项");
        assertTrue(confirmService.settle(id, false), "回执拒绝应成功");
        String out = fut.get(15, java.util.concurrent.TimeUnit.SECONDS);
        assertTrue(out.contains("用户未确认"), "显式拒绝应返回拒绝文案: " + out);
        assertFalse(out.contains("exitCode"), "拒绝后不应真的执行");
        var items = new ShellHistoryStore(jdbc(), p).recent(10);
        assertTrue(items.stream().anyMatch(m -> String.valueOf(m.get("summary")).contains("危险命令未确认")),
                "显式拒绝要留痕: " + items);
    }

    @Test
    void 总闸可在运行时切换且立即生效() throws Exception {
        ShellProperties p = props(false, "auto");
        ShellSettings s = settings(p);
        ShellTools t = tools(p, s);

        assertTrue(t.executeCommand("echo hi", 1).contains("未开启"));
        s.setEnabled(true);
        String out = t.executeCommand(echoCmd("toggled"), 3);
        assertTrue(out.contains("exitCode: 0"), "开闸后应可执行，实际: " + out);
        assertTrue(out.contains("toggled"));
    }

    // ==================== 执行 ====================

    @Test
    void auto模式执行echo并返回stdout() throws Exception {
        ShellTools t = tools(props(true, "auto"));
        String out = t.executeCommand(echoCmd("himate-ok"), 3);
        assertTrue(out.contains("exitCode: 0"), "应成功退出，实际: " + out);
        assertTrue(out.contains("himate-ok"), "应包含输出");
        assertTrue(out.contains("--- stdout ---"));
    }

    @Test
    void 默认工作目录为配置目录() throws Exception {
        ShellTools t = tools(props(true, "auto"));
        assertEquals(tempDir.toRealPath(), t.cwd());
    }

    @Test
    void 指定允许目录内的cwd可执行() throws Exception {
        Path allowed = Files.createDirectories(tempDir.resolve("allowed"));
        ShellProperties p = props(true, "auto");
        ShellSettings s = settings(p);
        s.setDirs(java.util.List.of(allowed.toString()));
        ShellTools t = tools(p, s);

        String out = t.executeCommand(echoCmd("nested"), 3, allowed.toString());
        assertTrue(out.contains("exitCode: 0"), "允许目录内应可执行，实际: " + out);
        assertTrue(out.contains("cwd: " + allowed.toRealPath()), "应回显实际 cwd，实际: " + out);
    }

    @Test
    void 允许目录外的cwd被拒绝执行() throws Exception {
        Path allowed = Files.createDirectories(tempDir.resolve("allowed"));
        Path other = Files.createDirectories(tempDir.resolve("other"));
        ShellProperties p = props(true, "auto");
        ShellSettings s = settings(p);
        s.setDirs(java.util.List.of(allowed.toString()));
        ShellTools t = tools(p, s);

        String out = t.executeCommand(echoCmd("nope"), 3, other.toString());
        assertTrue(out.contains("不在允许范围"), "越界目录应被拒绝，实际: " + out);
        assertFalse(out.contains("exitCode"), "不应真的执行");
    }

    @Test
    void 用父目录穿越绕过会被归一化拒绝() throws Exception {
        Path allowed = Files.createDirectories(tempDir.resolve("allowed"));
        Path other = Files.createDirectories(tempDir.resolve("other"));
        ShellProperties p = props(true, "auto");
        ShellSettings s = settings(p);
        s.setDirs(java.util.List.of(allowed.toString()));
        ShellTools t = tools(p, s);

        String out = t.executeCommand(echoCmd("traverse"), 3, allowed + "/../other");
        assertTrue(out.contains("不在允许范围"), ".. 穿越应被归一化拦截，实际: " + out);
        assertTrue(other.toFile().exists());
    }

    @Test
    void 不存在的cwd被拒绝() throws Exception {
        ShellTools t = tools(props(true, "auto"));
        String out = t.executeCommand(echoCmd("ghost"), 3, tempDir.resolve("no-such-dir").toString());
        assertTrue(out.contains("工作目录不存在"), "实际: " + out);
    }

    @Test
    void 超时被强杀() throws Exception {
        ShellProperties p = props(true, "auto");
        p.setMaxTimeoutSeconds(1);
        ShellTools t = tools(p);
        String cmd = isWindows() ? "ping -n 6 127.0.0.1" : "sleep 5";
        String out = t.executeCommand(cmd, 1);
        assertTrue(out.contains("超时") || out.contains("强制终止"), "应超时终止，实际: " + out);
    }

    @Test
    void 请求超时被钳制到上限() throws Exception {
        ShellProperties p = props(true, "auto");
        p.setMaxTimeoutSeconds(1);
        ShellTools t = tools(p);
        String cmd = isWindows() ? "ping -n 6 127.0.0.1" : "sleep 5";
        // 请求 999s，实际必须按 1s 上限执行
        long started = System.currentTimeMillis();
        t.executeCommand(cmd, 999);
        assertTrue(System.currentTimeMillis() - started < 4500, "不能真的等 999s");
    }

    // ==================== shell 选择（Windows 优先 bash→PowerShell→cmd） ====================

    @Test
    void shell配置cmd时直选cmd并执行() throws Exception {
        // cmd 直选是 Windows 探测链行为；非 Windows 恒用 sh（ShellLocator.resolve 短路），
        // 断言在本平台不成立，跳过（评审：环境自适应）
        org.junit.jupiter.api.Assumptions.assumeTrue(isWindows(), "非 Windows 恒用 sh，cmd 直选语义不适用");
        ShellProperties p = props(true, "auto");
        ShellSettings s = settings(p);
        ShellTools t = tools(p, s);
        s.setShell("cmd");
        assertTrue(t.resolvedShell().startsWith("cmd"), "cmd 直选应解析为 cmd: " + t.resolvedShell());
        String out = t.executeCommand(echoCmd("himate-cmd"), 3);
        assertTrue(out.contains("exitCode: 0"), "cmd 下 echo 应成功: " + out);
    }

    @Test
    void 执行摘要带实际shell且auto本机选bash() throws Exception {
        ShellTools t = tools(props(true, "auto"));
        String out = t.executeCommand(echoCmd("himate-shell"), 3);
        assertTrue(out.contains("shell: "), "执行摘要应带 shell 行: " + out);
        if (isWindows()) {
            assertTrue(out.contains("shell: bash"), "本机装了 Git Bash，auto 应选 bash: " + out);
        }
    }

    @Test
    void 切换shell配置后解析即时变化() throws Exception {
        ShellProperties p = props(true, "auto");
        ShellSettings s = settings(p);
        ShellTools t = tools(p, s);
        String before = t.resolvedShell();
        s.setShell("cmd");
        String after = t.resolvedShell();
        if (isWindows()) {
            assertNotEquals(before, after, "配置切换应重探（缓存按配置键控）");
            assertTrue(after.startsWith("cmd"), "切换后应解析为 cmd: " + after);
        } else {
            // 非 Windows：resolve 短路恒用 sh，配置不参与解析——缓存重探结果不变
            assertTrue(after.startsWith("sh"), "非 Windows 恒用 sh: " + after);
        }
    }

    // ==================== 截断 ====================

    @Test
    void 输出超过上限时截断并标记() {
        String big = "x".repeat(5000);
        ShellTools.Capped capped = ShellTools.readCapped(
                new ByteArrayInputStream(big.getBytes(StandardCharsets.UTF_8)), 1024);
        assertEquals(1024, capped.bytes().length);
        assertTrue(capped.truncated());
    }

    @Test
    void 未超上限不标记截断() {
        ShellTools.Capped capped = ShellTools.readCapped(
                new ByteArrayInputStream("short".getBytes(StandardCharsets.UTF_8)), 1024);
        assertEquals("short", new String(capped.bytes(), StandardCharsets.UTF_8));
        assertFalse(capped.truncated());
    }

    // ==================== 历史 ====================

    @Test
    void 执行写入历史并按上限修剪() throws Exception {
        ShellProperties p = props(true, "auto");
        p.setHistoryLimit(3);
        ShellTools t = tools(p);
        for (int i = 0; i < 5; i++) {
            t.executeCommand(echoCmd("run" + i), 3);
        }
        ShellHistoryStore history = new ShellHistoryStore(jdbc(), p);
        var items = history.recent(10);
        assertEquals(3, items.size(), "环形上限 3 条");
        Map<String, Object> latest = items.get(0);
        assertEquals("auto", latest.get("mode"));
        assertEquals(0, latest.get("exitCode"));
    }

    @Test
    void 清空历史后为空且返回删除条数() throws Exception {
        ShellProperties p = props(true, "auto");
        ShellTools t = tools(p);
        t.executeCommand(echoCmd("one"), 3);
        t.executeCommand(echoCmd("two"), 3);
        ShellHistoryStore history = new ShellHistoryStore(jdbc(), p);
        assertEquals(2, history.recent(10).size());

        assertEquals(2, history.clear(), "清空返回删除条数");
        assertEquals(0, history.recent(10).size());
        assertEquals(0, history.clear(), "再清空删除 0 条");
    }

    @Test
    void 被拦截的命令也记历史() throws Exception {
        ShellProperties p = props(true, "auto");
        ShellTools t = tools(p);
        t.executeCommand("mkfs.ext4 /dev/sda", 1);
        var items = new ShellHistoryStore(jdbc(), p).recent(5);
        assertFalse(items.isEmpty());
        assertTrue(String.valueOf(items.get(0).get("summary")).contains("拦截"));
    }

    // ==================== 后台命令（M3-2-B） ====================

    @Test
    void 后台命令立即返回jobId且结果可查() throws Exception {
        ShellProperties p = props(true, "auto");
        ShellTools t = tools(p);
        String started = t.executeCommandBackground(echoCmd("bg-hello"), 5, null, null, null);
        assertTrue(started.contains("jobId="), "应立即返回 jobId：" + started);
        String jobId = started.substring(started.indexOf("jobId=") + 6).split("\\s")[0];

        // 轮询等待完成（后台线程异步落结果）
        String result = "";
        for (int i = 0; i < 100; i++) {
            result = t.checkJob(jobId, null);
            if (!result.contains("仍在运行")) {
                break;
            }
            Thread.sleep(100);
        }
        assertTrue(result.contains("exitCode: 0"), "应返回 exitCode 0：" + result);
        assertTrue(result.contains("bg-hello"), "应含 stdout 内容：" + result);
    }

    @Test
    void 后台命令未完成时返回仍在运行() throws Exception {
        ShellProperties p = props(true, "auto");
        ShellTools t = tools(p);
        // 用 sleep 保证查询时仍在跑（Windows 无 sleep 命令，跳过）
        if (isWindows()) {
            return;
        }
        String started = t.executeCommandBackground("sleep 3", 5, null, null, null);
        String jobId = started.substring(started.indexOf("jobId=") + 6).split("\\s")[0];
        String result = t.checkJob(jobId, null);
        assertTrue(result.contains("仍在运行"), "未完成应返回仍在运行：" + result);
    }

    @Test
    void 后台命令拒绝危险命令并引导同步路径() throws Exception {
        ShellProperties p = props(true, "auto");
        p.setBlockedPatterns(List.of("(?i)himate-guard-probe"));
        ShellTools t = tools(p);
        String result = t.executeCommandBackground("echo himate-guard-probe", 1, null, null, null);
        assertTrue(result.contains("不支持后台执行"), "guarded 应被拒：" + result);
        assertTrue(result.contains("executeCommand"), "应引导同步路径：" + result);
    }

    @Test
    void 后台命令对fatal硬拒且不引导同步路径() throws Exception {
        ShellTools t = tools(props(true, "auto"));
        String result = t.executeCommandBackground("rm -rf /", 1, null, null, null);
        assertTrue(result.contains("不提供放行通道"), "fatal 应硬拒：" + result);
        assertFalse(result.contains("请改用 executeCommand"), "fatal 不应引导同步确认路径：" + result);
    }

    // ==================== fatal 硬拒 ====================

    @Test
    void fatal硬拒不登记确认项且留痕() throws Exception {
        ShellProperties p = props(true, "auto");
        p.setFatalPatterns(List.of("(?i)himate-fatal-probe"));
        ShellConfirmService confirmService = new ShellConfirmService(null);
        ShellTools t = new ShellTools(p, new ShellGuard(p), confirmService, settings(p),
                new ShellHistoryStore(jdbc(), p), new SubprocessEnv(), null,
                new top.dddpeter.himate.service.StopSignalRegistry());
        String out = t.executeCommand("echo himate-fatal-probe", 5, null, "sess-fatal");
        assertTrue(out.contains("不提供放行通道"), "应硬拒: " + out);
        assertFalse(out.contains("exitCode"), "硬拒不应执行");
        assertTrue(confirmService.pending().isEmpty(), "硬拒不登记确认项: " + confirmService.pending());
        var items = new ShellHistoryStore(jdbc(), p).recent(10);
        assertTrue(items.stream().anyMatch(m -> String.valueOf(m.get("summary")).contains("已拦截（不可放行）")),
                "硬拒要留痕: " + items);
    }

    @Test
    void 本轮全部放行通行证对fatal无效() throws Exception {
        ShellProperties p = props(true, "auto");
        p.setFatalPatterns(List.of("(?i)himate-fatal-probe"));
        ShellConfirmService confirmService = new ShellConfirmService(null);
        ShellTools t = new ShellTools(p, new ShellGuard(p), confirmService, settings(p),
                new ShellHistoryStore(jdbc(), p), new SubprocessEnv(), null,
                new top.dddpeter.himate.service.StopSignalRegistry());
        // 通行证只能经「本轮全部放行」回执发放：先登记一条确认项再 settleWithRound
        String seed = confirmService.request("sess-pass", "echo seed", "seed", "shell");
        assertTrue(confirmService.settleWithRound(seed), "应成功发放通行证");
        assertTrue(confirmService.roundAllowAll("sess-pass"));
        String out = t.executeCommand("echo himate-fatal-probe", 5, null, "sess-pass");
        assertTrue(out.contains("不提供放行通道"), "通行证不能放行 fatal: " + out);
    }

    @Test
    void fatalHardBlock关闭时退回弹卡() throws Exception {
        ShellProperties p = props(true, "auto");
        p.setFatalPatterns(List.of("(?i)himate-fatal-probe"));
        p.setFatalHardBlock(false);
        ShellTools t = tools(p);
        String out = t.executeCommand("echo himate-fatal-probe", 5, null, "sess-escape");
        assertTrue(out.contains("用户未确认"), "逃生阀打开时 fatal 退回弹卡: " + out);
    }

    @Test
    void 后台命令受总闸与模式门约束() throws Exception {
        ShellProperties off = props(false, "auto");
        String denied = tools(off).executeCommandBackground(echoCmd("x"), 3, null, null, null);
        assertTrue(denied.contains("未开启"), "总闸关闭应拒绝：" + denied);

        ShellProperties modeOff = props(true, "off");
        String modeDenied = tools(modeOff).executeCommandBackground(echoCmd("x"), 3, null, null, null);
        assertTrue(modeDenied.contains("关闭状态"), "模式 off 应拒绝：" + modeDenied);
    }

    @Test
    void 未知jobId返回明确提示() throws Exception {
        ShellProperties p = props(true, "auto");
        ShellTools t = tools(p);
        String result = t.checkJob("job-does-not-exist", null);
        assertTrue(result.contains("找不到"), "未知 jobId 应明确提示：" + result);
    }
}