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
 */
class StoragePathServiceTest {

    @TempDir
    Path tmp;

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
}
