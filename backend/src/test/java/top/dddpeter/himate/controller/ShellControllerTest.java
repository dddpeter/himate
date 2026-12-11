package top.dddpeter.himate.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.mock.env.MockEnvironment;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.ProjectStore;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.runtime.SubprocessEnv;
import top.dddpeter.himate.tools.ShellConfirmService;
import top.dddpeter.himate.tools.ShellGuard;
import top.dddpeter.himate.tools.ShellHistoryStore;
import top.dddpeter.himate.tools.ShellProperties;
import top.dddpeter.himate.tools.ShellSettings;
import top.dddpeter.himate.tools.ShellTools;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ShellController 单测：status 的 shell 配置/选项/实际解析展示、setShell 校验与持久化。 */
class ShellControllerTest {

    @TempDir
    Path tempDir;

    private final Map<String, String> kv = new HashMap<>();

    private SessionMetaStore memoryStore() {
        return new SessionMetaStore(null) {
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

    private ProjectStore emptyProjects() {
        return new ProjectStore(null, new com.fasterxml.jackson.databind.ObjectMapper(), memoryStore()) {
            @Override
            public List<Path> existingDirs() {
                return List.of();
            }

            @Override
            public ProjectStore.Project projectOfSession(String sessionId) {
                return null;
            }
        };
    }

    private JdbcTemplate jdbc() throws Exception {
        SimpleDriverDataSource ds = new SimpleDriverDataSource();
        ds.setDriverClass(Class.forName("org.sqlite.JDBC").asSubclass(Driver.class));
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("himate.db").toAbsolutePath());
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return jdbc;
    }

    private top.dddpeter.himate.tools.StoragePathService storagePaths() {
        return new top.dddpeter.himate.tools.StoragePathService(
                org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class),
                tempDir.resolve("storage").toString());
    }

    private ShellController controller(ShellProperties p) throws Exception {
        ShellSettings settings = new ShellSettings(memoryStore(), emptyProjects(), p, storagePaths());
        ShellTools tools = new ShellTools(p, new ShellGuard(p), new ShellConfirmService(null), settings,
                new ShellHistoryStore(jdbc(), p), new SubprocessEnv(), null,
                new top.dddpeter.himate.service.StopSignalRegistry());
        return new ShellController(p, settings, new ShellConfirmService(null),
                new ShellHistoryStore(jdbc(), p), tools);
    }

    private ShellProperties props() {
        ShellProperties p = new ShellProperties();
        p.setAllowed(true);
        p.setMode("auto");
        p.setCwd(tempDir.toString());
        return p;
    }

    @Test
    void status带shell配置选项与实际解析结果() throws Exception {
        Map<String, Object> status = controller(props()).status();
        assertEquals("auto", status.get("shell"), "默认应为 auto");
        assertTrue(((List<?>) status.get("shells")).containsAll(List.of("auto", "bash", "powershell", "cmd")),
                "应暴露全部可选项: " + status.get("shells"));
        String resolved = String.valueOf(status.get("shellResolved"));
        assertFalse(resolved.isBlank(), "实际解析结果不应为空");
        assertFalse("null".equals(resolved), "实际解析结果不应缺失");
    }

    @Test
    void setShell合法关键字切换并持久化() throws Exception {
        ShellProperties p = props();
        ShellController c = controller(p);
        Map<String, Object> resp = c.setShell(Map.of("shell", "cmd"));
        assertEquals(Boolean.TRUE, resp.get("ok"), "合法关键字应成功: " + resp);
        assertEquals("cmd", resp.get("shell"));
        assertEquals("cmd", kv.get(ShellSettings.KEY_SHELL), "应落库");
        assertEquals("cmd", new ShellSettings(memoryStore(), emptyProjects(), p,
                storagePaths()).shell(), "重建可读回");
    }

    @Test
    void setShell自定义路径存在才接受() throws Exception {
        ShellController c = controller(props());
        Map<String, Object> bad = c.setShell(Map.of("shell", "D:\\gone\\bash.exe"));
        assertEquals(Boolean.FALSE, bad.get("ok"), "不存在的路径应拒绝: " + bad);
        assertTrue(String.valueOf(bad.get("error")).contains("非法"), "应说明非法: " + bad);

        Path exe = tempDir.resolve("mybash.exe");
        Files.write(exe, new byte[]{1});
        Map<String, Object> good = c.setShell(Map.of("shell", exe.toString()));
        assertEquals(Boolean.TRUE, good.get("ok"), "存在的可执行文件应接受: " + good);
        assertEquals(exe.toString(), good.get("shell"));
    }

    @Test
    void setShell未知关键字与缺参数被拒() throws Exception {
        ShellController c = controller(props());
        Map<String, Object> unknown = c.setShell(Map.of("shell", "zsh"));
        assertEquals(Boolean.FALSE, unknown.get("ok"), "未知关键字应拒绝: " + unknown);
        Map<String, Object> missing = c.setShell(Map.of());
        assertEquals(Boolean.FALSE, missing.get("ok"), "缺参数应拒绝: " + missing);
        Map<String, Object> nullBody = c.setShell(null);
        assertEquals(Boolean.FALSE, nullBody.get("ok"), "空 body 应拒绝: " + nullBody);
    }
}
