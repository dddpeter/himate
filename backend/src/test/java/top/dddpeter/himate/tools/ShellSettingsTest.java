package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import top.dddpeter.himate.db.ProjectStore;
import top.dddpeter.himate.db.SessionMetaStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ShellSettings 单测：总闸/模式持久化、默认允许目录、目录增删与校验、cwd 范围判定、
 * 项目目录并入有效允许目录与会话感知默认 cwd。
 *
 * <p>用内存 KV 代替 SQLite，不碰真实 ~/.himate；目录集中在 @TempDir 下，
 * 同时验证 ~ 展开与 .. 穿越归一化。ProjectStore 用桩（不碰库）。
 */
class ShellSettingsTest {

    @TempDir
    Path tempDir;

    private final java.util.Map<String, String> kv = new java.util.HashMap<>();

    private SessionMetaStore store() {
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

    /** 无项目的 ProjectStore 桩。 */
    private ProjectStore emptyProjects() {
        return new ProjectStore(null, new com.fasterxml.jackson.databind.ObjectMapper(), store()) {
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

    /** 返回固定项目（dir + env，仅对 sessionProject 绑定的会话生效）的 ProjectStore 桩。 */
    private ProjectStore projectStore(Path dir, String boundSessionId) {
        return new ProjectStore(null, new com.fasterxml.jackson.databind.ObjectMapper(), store()) {
            @Override
            public List<Path> existingDirs() {
                return List.of(dir);
            }

            @Override
            public ProjectStore.Project projectOfSession(String sessionId) {
                return boundSessionId.equals(sessionId)
                        ? new ProjectStore.Project("p1", "demo", List.of(dir.toString()),
                                Map.of("PROJ_VAR", "v"), 0, 0)
                        : null;
            }
        };
    }

    private ShellProperties props(boolean allowed, String mode, Path cwd) {
        ShellProperties p = new ShellProperties();
        p.setAllowed(allowed);
        p.setMode(mode);
        p.setCwd(cwd.toString());
        return p;
    }

    private ShellSettings settings(Path cwd) {
        return new ShellSettings(store(), emptyProjects(), props(false, "confirm", cwd), storagePaths());
    }

    private top.dddpeter.himate.tools.StoragePathService storagePaths() {
        return new top.dddpeter.himate.tools.StoragePathService(
                store(), tempDir.resolve("storage").toString());
    }

    @Test
    void 默认允许目录包含应用目录与用户目录() {
        ShellSettings s = settings(tempDir);
        String home = System.getProperty("user.home");
        List<String> dirs = s.dirs().stream().map(Path::toString).toList();
        assertTrue(dirs.stream().anyMatch(d -> d.equals(Path.of(home, ".himate").toAbsolutePath().normalize().toString())
                || d.endsWith(".himate")), "默认应包含 ~/.himate，实际: " + dirs);
        assertTrue(dirs.stream().anyMatch(d -> d.equals(Path.of(home).toAbsolutePath().normalize().toString())),
                "默认应包含用户目录，实际: " + dirs);
    }

    @Test
    void 默认工作目录自动并入允许列表() throws Exception {
        ShellSettings s = settings(tempDir);
        assertTrue(s.isAllowed(tempDir), "默认 cwd 必须可执行，实际: " + s.dirs());
        assertEquals(tempDir.toRealPath(), s.resolveCwd(null));
    }

    @Test
    void 总闸开关持久化并在重建后保留() {
        ShellSettings s = settings(tempDir);
        assertFalse(s.enabled(), "未设置时取 yml 默认 false");
        s.setEnabled(true);
        assertEquals("true", kv.get(ShellSettings.KEY_ENABLED));

        ShellSettings reloaded = new ShellSettings(store(), emptyProjects(),
                props(false, "confirm", tempDir), storagePaths());
        assertTrue(reloaded.enabled(), "重建后应从库里读回 true");
    }

    @Test
    void 模式切换持久化且非法值被拒() {
        ShellSettings s = settings(tempDir);
        assertEquals("auto", s.mode());
        s.setMode("off");
        assertEquals("off", new ShellSettings(store(), emptyProjects(),
                props(false, "auto", tempDir), storagePaths()).mode());
        assertThrows(IllegalArgumentException.class, () -> s.setMode("yolo"));
        assertEquals("auto", s.setMode("confirm"), "存量 confirm 入口静默迁移为 auto");
    }

    @Test
    void 存量confirm模式迁移为auto() {
        // 确认链路下线：库里残留的 confirm 读取时归一为 auto，不留悬空模式
        kv.put(ShellSettings.KEY_MODE, "confirm");
        assertEquals("auto", new ShellSettings(store(), emptyProjects(),
                props(false, "off", tempDir), storagePaths()).mode());
    }

    @Test
    void 设置目录后立即生效并去重() throws Exception {
        Path a = Files.createDirectories(tempDir.resolve("a"));
        Path b = Files.createDirectories(tempDir.resolve("b"));
        ShellSettings s = settings(tempDir);

        List<String> saved = s.setDirs(List.of(a.toString(), b.toString(), a + "/"));
        assertEquals(2, saved.size(), "重复目录应去重，实际: " + saved);
        assertTrue(s.isAllowed(a));
        assertTrue(s.isAllowed(b));
    }

    @Test
    void 空目录列表被拒绝() {
        ShellSettings s = settings(tempDir);
        assertThrows(IllegalArgumentException.class, () -> s.setDirs(List.of()));
        assertThrows(IllegalArgumentException.class, () -> s.setDirs(List.of("  ")));
    }

    @Test
    void 不存在或非目录的路径被拒绝() throws Exception {
        ShellSettings s = settings(tempDir);
        Path ghost = tempDir.resolve("ghost");
        assertThrows(IllegalArgumentException.class, () -> s.setDirs(List.of(ghost.toString())));
        Path file = Files.writeString(tempDir.resolve("plain.txt"), "x");
        assertThrows(IllegalArgumentException.class, () -> s.setDirs(List.of(file.toString())));
    }

    @Test
    void 子目录与外层目录都允许() throws Exception {
        Path allowed = Files.createDirectories(tempDir.resolve("allowed"));
        Path nested = Files.createDirectories(allowed.resolve("nested/deeper"));
        ShellSettings s = settings(tempDir);
        s.setDirs(List.of(allowed.toString()));

        assertEquals(nested.toRealPath(), s.resolveCwd(nested.toString()));
        assertEquals(allowed.toRealPath(), s.resolveCwd(allowed.toString()));
    }

    @Test
    void 兄弟目录与父目录穿越被拒绝() throws Exception {
        Path allowed = Files.createDirectories(tempDir.resolve("allowed"));
        Path other = Files.createDirectories(tempDir.resolve("other"));
        ShellSettings s = settings(tempDir);
        s.setDirs(List.of(allowed.toString()));

        assertThrows(IllegalArgumentException.class, () -> s.resolveCwd(other.toString()));
        assertThrows(IllegalArgumentException.class, () -> s.resolveCwd(allowed + "/../other"));
        assertFalse(s.isAllowed(other));
    }

    @Test
    void 默认目录被移除后未指定cwd也会被拒() throws Exception {
        Path elsewhere = Files.createDirectories(tempDir.resolve("elsewhere"));
        ShellSettings s = settings(tempDir);
        s.setDirs(List.of(elsewhere.toString()));
        // 默认 cwd（tempDir）已被移除出允许列表 → 不指定 cwd 也必须拒绝，避免"偷偷越界"
        assertThrows(IllegalArgumentException.class, () -> s.resolveCwd(null));
        assertEquals(elsewhere.toRealPath(), s.resolveCwd(elsewhere.toString()));
    }

    @Test
    void 同名前缀的兄弟目录不被当作子目录() throws Exception {
        // 回归：C:\Users 与 C:\Users-x 这类「前缀相同」的路径必须按路径段比较，不能按字符串前缀
        Path allowed = Files.createDirectories(tempDir.resolve("work"));
        Path lookalike = Files.createDirectories(tempDir.resolve("work-evil"));
        ShellSettings s = settings(tempDir);
        s.setDirs(List.of(allowed.toString()));

        assertFalse(s.isAllowed(lookalike), "work-evil 不是 work 的子目录");
        assertThrows(IllegalArgumentException.class, () -> s.resolveCwd(lookalike.toString()));
        assertEquals(allowed.toRealPath(), s.resolveCwd(allowed.toString()));
    }

    @Test
    void 相对路径按当前进程目录解析() throws Exception {
        Path allowed = Files.createDirectories(tempDir.resolve("rel"));
        ShellSettings s = settings(tempDir);
        s.setDirs(List.of(allowed.toString()));
        // "." 解析到进程工作目录（项目根），通常不在允许列表内 → 拒绝
        assertThrows(IllegalArgumentException.class, () -> s.resolveCwd("."));
    }

    // ==================== 项目目录并入 ====================

    @Test
    void 项目目录自动并入有效允许目录() throws Exception {
        Path projectDir = Files.createDirectories(tempDir.resolve("my-project"));
        Path userDir = Files.createDirectories(tempDir.resolve("user-dir"));
        ShellSettings s = new ShellSettings(store(), projectStore(projectDir, "s1"),
                props(false, "confirm", tempDir), storagePaths());
        s.setDirs(List.of(userDir.toString()));

        // 用户目录列表不含项目目录，但有效目录含
        assertFalse(s.dirs().stream().anyMatch(projectDir.toRealPath()::equals),
                "用户配置目录不应包含项目目录");
        assertTrue(s.effectiveDirs().stream().anyMatch(projectDir.toRealPath()::equals),
                "有效允许目录应并入项目目录");
        assertTrue(s.isAllowed(projectDir), "项目目录内路径应放行");
        assertEquals(projectDir.toRealPath(), s.resolveCwd(projectDir.toString()),
                "项目目录可直接作为 cwd");
    }

    @Test
    void 项目会话默认cwd取项目目录() throws Exception {
        Path projectDir = Files.createDirectories(tempDir.resolve("proj-cwd"));
        ShellSettings s = new ShellSettings(store(), projectStore(projectDir, "s-proj"),
                props(false, "confirm", tempDir), storagePaths());
        s.setDirs(List.of(tempDir.toRealPath().toString()));

        assertEquals(projectDir.toRealPath(), s.resolveCwd(null, "s-proj"),
                "归属项目的会话默认 cwd 应为项目目录");
        assertEquals(tempDir.toRealPath(), s.resolveCwd(null, "s-other"),
                "未归属项目的会话默认 cwd 仍为全局默认");
        assertEquals(tempDir.toRealPath(), s.resolveCwd(null, null), "无会话时用全局默认");
        assertEquals(projectDir.toRealPath(), s.defaultCwd("s-proj"));
    }

    @Test
    void shell默认auto且切换持久化重建后保留() {
        ShellSettings s = settings(tempDir);
        assertEquals("auto", s.shell(), "未设置时默认 auto");
        s.setShell("powershell");
        assertEquals("powershell", s.shell());
        assertEquals("powershell", kv.get(ShellSettings.KEY_SHELL));

        ShellSettings reloaded = new ShellSettings(store(), emptyProjects(),
                props(false, "confirm", tempDir), storagePaths());
        assertEquals("powershell", reloaded.shell(), "重建后应从库里读回");
    }

    @Test
    void shell关键字大小写归一() {
        ShellSettings s = settings(tempDir);
        s.setShell("BASH");
        assertEquals("bash", s.shell(), "关键字应大小写归一");
    }

    /**
     * 单次执行上限运行时可配且持久化（2026-12-26 孤儿进程事故）。
     *
     * <p>上限必须能超过 120s：外层工具预算跟着它走，否则长任务被外层先掐断、
     * 内层进程继续跑成孤儿。
     */
    @Test
    void 单次执行上限可运行时调高且持久化() {
        ShellSettings s = settings(tempDir);
        assertEquals(120, s.maxTimeoutSeconds(), "未设置时取 yml 默认 120");
        s.setMaxTimeoutSeconds(600);
        assertEquals(600, s.maxTimeoutSeconds());
        assertEquals("600", kv.get(ShellSettings.KEY_MAX_TIMEOUT_SECONDS));

        ShellSettings reloaded = new ShellSettings(store(), emptyProjects(),
                props(false, "confirm", tempDir), storagePaths());
        assertEquals(600, reloaded.maxTimeoutSeconds(), "重建后应从库里读回");
    }

    @Test
    void 单次执行上限越界被拒() {
        ShellSettings s = settings(tempDir);
        assertThrows(IllegalArgumentException.class, () -> s.setMaxTimeoutSeconds(0));
        assertThrows(IllegalArgumentException.class, () -> s.setMaxTimeoutSeconds(-1));
        assertThrows(IllegalArgumentException.class, () -> s.setMaxTimeoutSeconds(3601));
        assertEquals(120, s.maxTimeoutSeconds(), "非法值不应改内存值");
    }

    @Test
    void 单次执行上限落库损坏时回落默认值() {
        kv.put(ShellSettings.KEY_MAX_TIMEOUT_SECONDS, "abc");
        ShellSettings s = new ShellSettings(store(), emptyProjects(),
                props(false, "confirm", tempDir), storagePaths());
        assertEquals(120, s.maxTimeoutSeconds(), "损坏值应回落默认，不应让上限变成 0");
    }

    @Test
    void shell非法关键字与不可用自定义路径被拒() throws Exception {
        ShellSettings s = settings(tempDir);
        assertThrows(IllegalArgumentException.class, () -> s.setShell("zsh"), "未知关键字应拒绝");
        assertThrows(IllegalArgumentException.class, () -> s.setShell(""), "空值应拒绝");
        assertThrows(IllegalArgumentException.class, () -> s.setShell(null), "null 应拒绝");
        assertThrows(IllegalArgumentException.class, () -> s.setShell(tempDir.resolve("no-such-shell.exe").toString()),
                "不存在的自定义路径应拒绝");
        assertThrows(IllegalArgumentException.class, () -> s.setShell(tempDir.toString()),
                "目录不能当 shell 可执行文件");

        Path fake = tempDir.resolve("mybash.exe");
        Files.write(fake, new byte[]{1});
        s.setShell(fake.toString());
        assertEquals(fake.toString(), s.shell(), "存在的可执行文件应可作为自定义 shell");
    }

    @Test
    void shell配置损坏时回退auto不崩() {
        kv.put(ShellSettings.KEY_SHELL, "");
        assertEquals("auto", settings(tempDir).shell(), "空值回退默认");
        kv.put(ShellSettings.KEY_SHELL, "garbage-value");
        assertEquals("garbage-value", settings(tempDir).shell(),
                "损坏值不崩、原样透传（运行时按降级链处理）");
    }

    @Test
    void 项目env覆盖经settings可见() {
        ShellSettings s = new ShellSettings(store(), projectStore(tempDir, "s-env"),
                props(false, "confirm", tempDir), storagePaths());
        assertEquals(Map.of("PROJ_VAR", "v"), s.projectEnvOf("s-env"));
        assertTrue(s.projectEnvOf("s-none").isEmpty(), "未归属项目无 env 覆盖");
        assertTrue(s.projectEnvOf(null).isEmpty());
    }
}