package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.mock.env.MockEnvironment;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.SessionMetaStore;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Driver;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ShellTools 单测（四维度）：
 * 总闸/模式门、黑名单拦截、输出截断、超时强杀、历史写库与环形修剪。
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

    private ShellTools tools(ShellProperties p) throws Exception {
        MockEnvironment env = new MockEnvironment();
        SessionMetaStore store = new SessionMetaStore(null) {
            private final java.util.Map<String, String> kv = new java.util.HashMap<>();
            @Override public String getConfig(String key) { return kv.get(key); }
            @Override public void putConfig(String key, String value) { kv.put(key, value); }
        };
        ShellModeStore modeStore = new ShellModeStore(store, p);
        return new ShellTools(p, new ShellGuard(p), new ShellConfirmService(), modeStore,
                new ShellHistoryStore(jdbc(), p), env);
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
        return isWindows() ? "echo " + text : "echo " + text;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    // ==================== 门禁 ====================

    @Test
    void 总闸关闭时拒绝执行() throws Exception {
        ShellTools t = tools(props(false, "auto"));
        assertFalse(t.enabled(), "总闸关闭时 enabled=false，AssistantRegistry 不注册该工具");
        assertTrue(t.executeCommand("echo hi", 1).contains("未开启"));
    }

    @Test
    void 模式off时拒绝执行() throws Exception {
        ShellTools t = tools(props(true, "off"));
        assertTrue(t.enabled());
        assertTrue(t.executeCommand("echo hi", 1).contains("关闭状态"));
    }

    @Test
    void 黑名单命令被拒绝且不执行() throws Exception {
        ShellTools t = tools(props(true, "auto"));
        String out = t.executeCommand("rm -rf /", 1);
        assertTrue(out.contains("安全策略拒绝"));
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
    void 工作目录锁死在配置目录() throws Exception {
        ShellTools t = tools(props(true, "auto"));
        assertEquals(tempDir.toAbsolutePath().normalize(), t.cwd());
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

    // ==================== 截断 ====================

    @Test
    void 输出超过上限时截断并标记() {
        String big = "x".repeat(5000);
        ShellTools.Capped capped = ShellTools.readCapped(
                new ByteArrayInputStream(big.getBytes(StandardCharsets.UTF_8)), 1024);
        assertEquals(1024, capped.text().length());
        assertTrue(capped.truncated());
    }

    @Test
    void 未超上限不标记截断() {
        ShellTools.Capped capped = ShellTools.readCapped(
                new ByteArrayInputStream("short".getBytes(StandardCharsets.UTF_8)), 1024);
        assertEquals("short", capped.text());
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
    void 被拦截的命令也记历史() throws Exception {
        ShellProperties p = props(true, "auto");
        ShellTools t = tools(p);
        t.executeCommand("mkfs.ext4 /dev/sda", 1);
        var items = new ShellHistoryStore(jdbc(), p).recent(5);
        assertFalse(items.isEmpty());
        assertTrue(String.valueOf(items.get(0).get("summary")).contains("拦截"));
    }
}
