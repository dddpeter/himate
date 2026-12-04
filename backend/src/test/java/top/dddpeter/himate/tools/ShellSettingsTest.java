package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import top.dddpeter.himate.db.SessionMetaStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ShellSettings 单测：总闸/模式持久化、默认允许目录、目录增删与校验、cwd 范围判定。
 *
 * <p>用内存 KV 代替 SQLite，不碰真实 ~/.himate；目录集中在 @TempDir 下，
 * 同时验证 ~ 展开与 .. 穿越归一化。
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

    private ShellProperties props(boolean allowed, String mode, Path cwd) {
        ShellProperties p = new ShellProperties();
        p.setAllowed(allowed);
        p.setMode(mode);
        p.setCwd(cwd.toString());
        return p;
    }

    private ShellSettings settings(Path cwd) {
        return new ShellSettings(store(), props(false, "confirm", cwd), new MockEnvironment());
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

        ShellSettings reloaded = new ShellSettings(store(), props(false, "confirm", tempDir), new MockEnvironment());
        assertTrue(reloaded.enabled(), "重建后应从库里读回 true");
    }

    @Test
    void 模式切换持久化且非法值被拒() {
        ShellSettings s = settings(tempDir);
        assertEquals("confirm", s.mode());
        s.setMode("auto");
        assertEquals("auto", new ShellSettings(store(), props(false, "confirm", tempDir), new MockEnvironment()).mode());
        assertThrows(IllegalArgumentException.class, () -> s.setMode("yolo"));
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
}