package top.dddpeter.himate.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import top.dddpeter.himate.memory.UserMemoryStore;
import top.dddpeter.himate.skills.SkillRegistry;
import top.dddpeter.himate.tools.FileStorageService;
import top.dddpeter.himate.tools.ShellSettings;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * RuntimeInfoService 单测：五段结构齐全、路径真实解析（存在性/大小）、子进程 PATH 透出、
 * 日志与技能/MCP 信息透出。
 *
 * <p>用真实 {@link UserMemoryStore} 与 {@link FileStorageService}（指向 @TempDir），
 * Shell/日志/技能/MCP 用 mock 注入固定值，避免依赖全局状态。
 */
class RuntimeInfoServiceTest {

    @TempDir
    Path tempDir;

    @SuppressWarnings("unchecked")
    private RuntimeInfoService service() throws Exception {
        MockEnvironment env = new MockEnvironment()
                .withProperty("spring.application.name", "himate")
                .withProperty("server.port", "8080");

        Path memoryDir = Files.createDirectories(tempDir.resolve("memory"));
        Files.writeString(memoryDir.resolve("USER.md"), "# 用户\n\n- 称呼：小彼\n");
        Files.writeString(memoryDir.resolve("MEMORY.md"), "- 事实一\n- 事实二\n");
        UserMemoryStore memoryStore = new UserMemoryStore(
                new MockEnvironment().withProperty("himate.memory-dir", memoryDir.toString()));

        Path storage = Files.createDirectories(tempDir.resolve("files"));
        Files.writeString(storage.resolve("a.txt"), "hello");
        FileStorageService fileStorage = new FileStorageService(new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), storage.toString()));

        ShellSettings shell = mock(ShellSettings.class);
        when(shell.enabled()).thenReturn(true);
        when(shell.mode()).thenReturn("confirm");
        when(shell.defaultCwd()).thenReturn(storage);
        when(shell.dirs()).thenReturn(List.of(memoryDir, storage));

        Path logDir = Files.createDirectories(tempDir.resolve("logs"));
        Files.writeString(logDir.resolve("himate.log"), "line1\nline2\n");
        top.dddpeter.himate.logging.LogDirSettings logSettings =
                mock(top.dddpeter.himate.logging.LogDirSettings.class);
        when(logSettings.current()).thenReturn(logDir);
        when(logSettings.source()).thenReturn("db");
        when(logSettings.defaultDir()).thenReturn(tempDir.resolve("default-logs"));

        SkillRegistry skills = mock(SkillRegistry.class);
        when(skills.roots()).thenReturn(List.of(tempDir.resolve("skills")));
        when(skills.list()).thenReturn(List.of());
        when(skills.active()).thenReturn(List.of());

        top.dddpeter.himate.config.McpManager mcp = mock(top.dddpeter.himate.config.McpManager.class);
        when(mcp.configPaths()).thenReturn(Map.of("user", tempDir.resolve("mcp.json").toString()));

        // 库路径现在从真实数据源 URL 解析，给一个指向 @TempDir 的 mock
        org.springframework.jdbc.datasource.SimpleDriverDataSource dataSource =
                mock(org.springframework.jdbc.datasource.SimpleDriverDataSource.class);
        when(dataSource.getUrl()).thenReturn("jdbc:sqlite:" + tempDir.resolve("himate.db").toAbsolutePath());

        return new RuntimeInfoService(env, memoryStore, fileStorage, shell, logSettings, skills, mcp,
                dataSource, new SubprocessEnv());
    }

    @Test
    @SuppressWarnings("unchecked")
    void 快照包含五段结构() throws Exception {
        Map<String, Object> snapshot = service().snapshot();
        assertTrue(snapshot.keySet().containsAll(List.of("app", "java", "os", "env", "paths")));
        assertNotNull(snapshot.get("app"));
        assertNotNull(snapshot.get("java"));
        assertNotNull(snapshot.get("os"));
        assertNotNull(snapshot.get("env"));
        assertNotNull(snapshot.get("paths"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void 子进程环境透出PATH与新增段() throws Exception {
        Map<String, Object> envSection = (Map<String, Object>) service().snapshot().get("env");
        String path = String.valueOf(envSection.get("path"));
        assertFalse(path.isBlank(), "任何系统都有 PATH");
        assertTrue((Integer) envSection.get("pathEntries") >= 1);
        // 不变量是集合包含（merged ⊇ parent）而非条数比较：合并会去重，
        // 而父进程 PATH 常有重复项，条数少于父进程属正常
        java.util.Set<String> mergedLower = new java.util.HashSet<>();
        for (String seg : path.split(java.util.regex.Pattern.quote(
                System.getProperty("os.name", "").toLowerCase().contains("win") ? ";" : ":"))) {
            if (!seg.isBlank()) {
                mergedLower.add(seg.strip().toLowerCase(java.util.Locale.ROOT));
            }
        }
        for (Map.Entry<String, String> e : System.getenv().entrySet()) {
            if (e.getKey().equalsIgnoreCase("PATH")) {
                for (String seg : e.getValue().split(java.util.regex.Pattern.quote(
                        System.getProperty("os.name", "").toLowerCase().contains("win") ? ";" : ":"))) {
                    if (!seg.isBlank()) {
                        assertTrue(mergedLower.contains(seg.strip().toLowerCase(java.util.Locale.ROOT)),
                                "父进程 PATH 段必须保留在合并结果里: " + seg);
                    }
                }
            }
        }
        assertNotNull(envSection.get("pathAdded"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void Java与系统信息来自真实运行时() throws Exception {
        Map<String, Object> java = (Map<String, Object>) service().snapshot().get("java");
        assertEquals(System.getProperty("java.version"), java.get("version"));
        assertEquals(System.getProperty("java.vendor"), java.get("vendor"));
        assertTrue(java.containsKey("vmName"));
        assertTrue((Integer) java.get("availableProcessors") >= 1);

        Map<String, Object> os = (Map<String, Object>) service().snapshot().get("os");
        assertEquals(System.getProperty("os.name"), os.get("name"));
        assertEquals(System.getProperty("user.home"), os.get("userHome"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void 记忆文件带存在性与字符行数() throws Exception {
        Map<String, Object> paths = (Map<String, Object>) service().snapshot().get("paths");
        Map<String, Object> user = (Map<String, Object>) paths.get("userProfile");
        assertEquals(Boolean.TRUE, user.get("exists"));
        assertTrue((Integer) user.get("chars") > 0);
        assertTrue((Integer) user.get("lines") >= 2);

        Map<String, Object> memory = (Map<String, Object>) paths.get("longTermMemory");
        assertEquals(Boolean.TRUE, memory.get("exists"));
        assertEquals(2, memory.get("lines"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void 日志目录透出主文件与错误文件() throws Exception {
        Map<String, Object> paths = (Map<String, Object>) service().snapshot().get("paths");
        Map<String, Object> logs = (Map<String, Object>) paths.get("logs");
        assertEquals("db", logs.get("source"));
        Map<String, Object> main = (Map<String, Object>) logs.get("main");
        assertEquals(Boolean.TRUE, main.get("exists"));
        assertTrue((Long) main.get("sizeBytes") > 0, "himate.log 有内容");

        Map<String, Object> error = (Map<String, Object>) logs.get("error");
        assertEquals(Boolean.FALSE, error.get("exists"), "测试环境没有 error 日志");
        List<?> files = (List<?>) logs.get("files");
        assertEquals(1, files.size(), "只列出实际存在的日志文件");
    }

    @Test
    @SuppressWarnings("unchecked")
    void 存储目录与本地命令信息透出() throws Exception {
        Map<String, Object> paths = (Map<String, Object>) service().snapshot().get("paths");
        Map<String, Object> storage = (Map<String, Object>) paths.get("storage");
        assertEquals(Boolean.TRUE, storage.get("exists"));
        assertEquals(1L, storage.get("fileCount"));

        Map<String, Object> shell = (Map<String, Object>) paths.get("shell");
        assertEquals(Boolean.TRUE, shell.get("allowed"));
        assertEquals("confirm", shell.get("mode"));
        assertEquals(2, ((List<?>) shell.get("dirs")).size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void 就绪摘要轻量且含端口与进程号() throws Exception {
        Map<String, Object> ready = service().readyInfo();
        assertEquals(Boolean.TRUE, ready.get("ready"));
        assertEquals("himate", ready.get("name"));
        assertEquals("8080", ready.get("port"));
        assertTrue((Long) ready.get("pid") > 0);
        assertTrue((Long) ready.get("uptimeSeconds") >= 0);
        assertNotNull(ready.get("version"));
        // 轻量端点不该带文件系统遍历产物
        assertFalse(ready.containsKey("paths"));
        assertFalse(ready.containsKey("java"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void 应用版本与构建时间来自构建资源() throws Exception {
        RuntimeInfoService svc = service();
        Map<String, Object> app = (Map<String, Object>) svc.snapshot().get("app");
        String version = String.valueOf(app.get("version"));
        assertFalse(version.isBlank(), "版本不能为空串");
        // 构建过滤后是注入值或 dev；绝不能把未替换的占位符暴露给界面
        assertFalse(version.startsWith("@"), "占位符未被 Maven 过滤替换: " + version);
        assertTrue(app.containsKey("buildTime"));
        String buildTime = String.valueOf(app.get("buildTime"));
        assertFalse(buildTime.startsWith("@"), "构建时间占位符未被过滤替换");
        // 就绪端点与快照版本一致（侧边栏/启动画面与设置页显示同一版本）
        Map<String, Object> ready = svc.readyInfo();
        assertEquals(version, String.valueOf(ready.get("version")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void 缺失目录按不存在处理不抛异常() throws Exception {
        RuntimeInfoService svc = service();
        Map<String, Object> paths = (Map<String, Object>) svc.snapshot().get("paths");
        Map<String, Object> skills = (Map<String, Object>) paths.get("skills");
        assertEquals(0, skills.get("total"));
        assertFalse(((List<?>) skills.get("dirs")).isEmpty());

        Map<String, Object> app = (Map<String, Object>) svc.snapshot().get("app");
        assertEquals("himate", app.get("name"));
        assertEquals("8080", app.get("port"));
        assertTrue((Long) app.get("uptimeSeconds") >= 0);
    }
}