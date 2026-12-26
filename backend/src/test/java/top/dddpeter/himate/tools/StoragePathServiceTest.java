package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.dddpeter.himate.db.SessionMetaStore;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 存储根运行时可变配置（2026-12-11 设置页热切）：app_config 优先于 yml 兜底、
 * set 校验（空值/同目录拒绝+持久化+volatile 生效）、恢复默认清定制值回退 yml/env。
 *
 * <p>系统目录的拦截按平台各验各的：Linux 的 {@code /etc} 等在 Windows 上会被解析成
 * {@code <盘符>:\etc}——那是个普通目录，被接受是对的。所以 Windows 上不能拿 {@code /etc}
 * 当「系统目录」的样例，而要用该平台真实的系统目录（由环境变量取，不写死盘符）。
 */
class StoragePathServiceTest {

    @TempDir
    Path tmp;

    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
            .contains("win");

    /** 本平台的系统目录样例（至少一个；取不到环境变量时返回空列表，相关断言跳过）。 */
    private static java.util.List<String> systemDirSamples() {
        if (!WINDOWS) {
            return java.util.List.of("/etc", "/etc/himate-files", "/proc/self");
        }
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String env : StoragePathService.WINDOWS_SYSTEM_DIR_ENVS) {
            String v = System.getenv(env);
            if (v != null && !v.isBlank()) {
                out.add(v);
                out.add(v + "\\himate-files");
            }
        }
        return out;
    }

    private StoragePathService newService(SessionMetaStore store, String fallback) {
        return new StoragePathService(store, fallback);
    }

    @Test
    void 无定制时用yml兜底() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        when(store.getConfig(StoragePathService.CONFIG_KEY)).thenReturn(null);
        StoragePathService s = newService(store, tmp.resolve("fb").toString());
        assertEquals(tmp.resolve("fb"), s.root());
        assertFalse(s.customized());
    }

    @Test
    void appConfig定制优先于兜底() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        Path custom = tmp.resolve("custom");
        when(store.getConfig(StoragePathService.CONFIG_KEY)).thenReturn(custom.toString());
        StoragePathService s = newService(store, tmp.resolve("fb").toString());
        assertEquals(custom, s.root());
        assertTrue(s.customized());
    }

    @Test
    void set切换生效并持久化() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        StoragePathService s = newService(store, tmp.resolve("fb").toString());
        Path next = tmp.resolve("next");
        s.set(next.toString());
        assertEquals(next, s.root());
        assertTrue(s.customized());
        verify(store).putConfig(StoragePathService.CONFIG_KEY, next.toString());
    }

    @Test
    void set拒绝空值与同目录() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        StoragePathService s = newService(store, tmp.resolve("fb").toString());
        assertThrows(IllegalArgumentException.class, () -> s.set(""));
        assertThrows(IllegalArgumentException.class, () -> s.set("  "));
        assertThrows(IllegalArgumentException.class, () -> s.set(tmp.resolve("fb").toString()), "与当前目录相同必须拒绝");
    }

    @Test
    void set目录会被创建() throws Exception {
        SessionMetaStore store = mock(SessionMetaStore.class);
        StoragePathService s = newService(store, tmp.resolve("fb").toString());
        Path nested = tmp.resolve("a/b/c");
        s.set(nested.toString());
        assertTrue(Files.isDirectory(nested), "set 必须自动创建目录");
    }

    @Test
    void 恢复默认清定制回退兜底() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        String fallback = tmp.resolve("fb").toString();
        StoragePathService s = newService(store, fallback);
        Path custom = tmp.resolve("custom");
        s.set(custom.toString());
        // 恢复默认：写空串（=未定制标记）并切回兜底
        s.resetToDefault();
        assertEquals(Path.of(fallback).toAbsolutePath().normalize(), s.root());
        assertFalse(s.customized());
        verify(store).putConfig(StoragePathService.CONFIG_KEY, "");
    }

    @Test
    void 空串定制值视同未定制() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        when(store.getConfig(anyString())).thenReturn("");
        StoragePathService s = newService(store, tmp.resolve("fb").toString());
        assertFalse(s.customized(), "空串=恢复默认后的标记，视同未定制");
        assertEquals(tmp.resolve("fb"), s.root());
    }

    // ---------- 存储根黑名单（2026-12-23 审计 P0：/files/** 免鉴权直出）----------

    @Test
    void 拒绝文件系统根目录() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        StoragePathService s = newService(store, tmp.resolve("fb").toString());
        assertThrows(IllegalArgumentException.class, () -> s.set("/"), "根目录会把整树暴露为免鉴权读取面");
    }

    @Test
    void 拒绝家目录与其上级() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        StoragePathService s = newService(store, tmp.resolve("fb").toString());
        Path home = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
        assertThrows(IllegalArgumentException.class, () -> s.set(home.toString()),
                "家目录内含 .himate（db 与模型密钥）");
        if (home.getParent() != null) {
            assertThrows(IllegalArgumentException.class, () -> s.set(home.getParent().toString()),
                    "家目录的上级同样覆盖家目录");
        }
    }

    @Test
    void 拒绝敏感点目录() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        StoragePathService s = newService(store, tmp.resolve("fb").toString());
        Path home = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
        assertThrows(IllegalArgumentException.class, () -> s.set(home.resolve(".himate").toString()));
        assertThrows(IllegalArgumentException.class, () -> s.set(home.resolve(".ssh").toString()));
        assertThrows(IllegalArgumentException.class, () -> s.set(home.resolve(".ssh/keys").toString()),
                "敏感目录内部同样拒绝");
    }

    @Test
    void 拒绝系统目录() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        StoragePathService s = newService(store, tmp.resolve("fb").toString());
        java.util.List<String> samples = systemDirSamples();
        org.junit.jupiter.api.Assumptions.assumeTrue(!samples.isEmpty(), "本平台取不到系统目录位置");
        for (String sys : samples) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> s.set(sys), sys);
            assertTrue(e.getMessage().contains("系统目录"), sys + " -> " + e.getMessage());
        }
    }

    @Test
    void 系统目录及其子目录在校验层即被拒() {
        // 直接验校验函数（不经 set 的「目录会被创建」副作用）：系统目录本身与其下任意子路径都拒
        java.util.List<String> samples = systemDirSamples();
        org.junit.jupiter.api.Assumptions.assumeTrue(!samples.isEmpty(), "本平台取不到系统目录位置");
        for (String sys : samples) {
            assertThrows(IllegalArgumentException.class,
                    () -> StoragePathService.validateRoot(Path.of(sys).toAbsolutePath().normalize()), sys);
        }
    }

    // ---------- Windows 兜底名单（2026-12-27 评审 P2-1：env 丢失时不放行系统目录）----------

    /** 环境变量全丢（git-bash 继承启动）时，盘根+目录名的兜底名单仍命中系统目录与其子目录。 */
    @Test
    void env缺失时Windows兜底名单仍拦系统目录() {
        // 模拟「C:\Program Files」形态：盘根 + 名单内目录名，不看任何环境变量
        java.util.List<Path> roots = java.util.List.of(Path.of("C:\\").toAbsolutePath().normalize());
        Path files = Path.of("C:\\Program Files").toAbsolutePath().normalize();
        Path nested = Path.of("C:\\Program Files\\Himate\\files").toAbsolutePath().normalize();
        assertTrue(StoragePathService.hitsWindowsFallback(files, roots), "系统目录本身");
        assertTrue(StoragePathService.hitsWindowsFallback(nested, roots), "系统目录子路径");
        assertTrue(StoragePathService.hitsWindowsFallback(
                Path.of("C:\\Windows").toAbsolutePath().normalize(), roots), "Windows 目录");
        assertTrue(StoragePathService.hitsWindowsFallback(
                Path.of("C:\\ProgramData\\himate").toAbsolutePath().normalize(), roots), "ProgramData 子路径");
    }

    /** 兜底名单不误伤合法数据盘路径；盘根集合为空（无 user.home/无 env）时天然放行。 */
    @Test
    void 兜底名单不误伤合法目录() {
        java.util.List<Path> roots = java.util.List.of(Path.of("C:\\").toAbsolutePath().normalize());
        assertFalse(StoragePathService.hitsWindowsFallback(
                Path.of("C:\\data\\files").toAbsolutePath().normalize(), roots), "普通数据目录");
        assertFalse(StoragePathService.hitsWindowsFallback(
                Path.of("C:\\Users\\me\\media").toAbsolutePath().normalize(), roots), "用户目录");
        assertFalse(StoragePathService.hitsWindowsFallback(
                Path.of("D:\\apps\\himate").toAbsolutePath().normalize(), roots), "另一块盘的普通目录");
        assertFalse(StoragePathService.hitsWindowsFallback(
                Path.of("C:\\ProgramFilez").toAbsolutePath().normalize(), roots), "名单目录名的近亲不算命中");
        assertFalse(StoragePathService.hitsWindowsFallback(
                Path.of("C:\\data").toAbsolutePath().normalize(), java.util.List.of()), "空盘根集合=无法判定=放行");
    }

    /** 全路径判定（validateRoot 真跑）：本机 Windows 上 env 在与否，系统目录都拦得住。 */
    @Test
    void validateRoot全路径Windows兜底生效() {
        org.junit.jupiter.api.Assumptions.assumeTrue(WINDOWS, "仅 Windows 本机跑全路径判定");
        java.util.List<Path> roots = StoragePathService.windowsSystemRootsFallback();
        org.junit.jupiter.api.Assumptions.assumeTrue(!roots.isEmpty(), "取不到盘根");
        for (Path root : roots) {
            for (String name : StoragePathService.WINDOWS_SYSTEM_DIR_NAMES) {
                Path sys = root.resolve(name).toAbsolutePath().normalize();
                IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                        () -> StoragePathService.validateRoot(sys), sys.toString());
                assertTrue(e.getMessage().contains("系统目录"), sys + " -> " + e.getMessage());
            }
        }
    }

    @Test
    void 合规目录照常切换() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        StoragePathService s = newService(store, tmp.resolve("fb").toString());
        Path ok = tmp.resolve("media/files");
        s.set(ok.toString());
        assertEquals(ok, s.root());
        assertTrue(s.customized());
    }

    @Test
    void 启动时历史违规定制值回退兜底而不阻断启动() throws Exception {
        SessionMetaStore store = mock(SessionMetaStore.class);
        Path fallback = tmp.resolve("fb");
        // 历史版本可能已把根存成系统目录；重启不能因此起不来。
        // 样例取本平台的系统目录：Windows 上 "/etc" 只是普通目录，验不出这条回退路径
        java.util.List<String> samples = systemDirSamples();
        org.junit.jupiter.api.Assumptions.assumeTrue(!samples.isEmpty(), "本平台取不到系统目录位置");
        when(store.getConfig(StoragePathService.CONFIG_KEY)).thenReturn(samples.get(0));
        StoragePathService s = newService(store, fallback.toString());
        assertEquals(fallback, s.root());
        assertFalse(s.customized(), "违规值视同未定制");
        assertTrue(Files.isDirectory(fallback));
    }
}
