package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.dddpeter.himate.db.SessionMetaStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 存储迁移状态机（2026-12-11 设置页「迁移并切换」）：启动校验（同根/目标在根内/目标非空
 * 拒绝）、整树拷贝（含 memory/ 子目录）、完成后自动切根、单飞防护。
 */
class StorageMigrationServiceTest {

    @TempDir
    Path tmp;

    private StoragePathService newService(Path initial) {
        SessionMetaStore store = mock(SessionMetaStore.class);
        return new StoragePathService(store, initial.toString());
    }

    @Test
    void 迁移完成整树拷贝并自动切根() throws Exception {
        Path old = tmp.resolve("old");
        Path mem = old.resolve("memory");
        Files.createDirectories(mem);
        Files.writeString(old.resolve("att-1.png"), "img");
        Files.writeString(mem.resolve("s1.json"), "[]");

        StoragePathService paths = newService(old);
        StorageMigrationService migration = new StorageMigrationService(paths);
        Path target = tmp.resolve("new");

        var started = migration.start(target.toString());
        assertEquals("running", started.get("state"));

        // 轮询等待后台完成（最多 5s）
        long deadline = System.currentTimeMillis() + 5000;
        while (!"done".equals(migration.status().get("state")) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals("done", migration.status().get("state"), "迁移应完成");
        assertTrue(Files.exists(target.resolve("att-1.png")), "根下散文件应拷入新根");
        assertTrue(Files.exists(target.resolve("memory/s1.json")), "memory/ 子目录应整树拷入");
        assertEquals(2, migration.status().get("copiedFiles"));
        assertEquals(target, paths.root(), "迁移完成后自动切根");
    }

    @Test
    void 同根拒绝() throws Exception {
        Path old = tmp.resolve("old");
        Files.createDirectories(old);
        StorageMigrationService migration = new StorageMigrationService(newService(old));
        assertThrows(IllegalArgumentException.class, () -> migration.start(old.toString()));
    }

    @Test
    void 目标在根内部拒绝_防递归自拷() throws Exception {
        Path old = tmp.resolve("old");
        Files.createDirectories(old.resolve("sub"));
        StorageMigrationService migration = new StorageMigrationService(newService(old));
        assertThrows(IllegalArgumentException.class, () -> migration.start(old.resolve("sub/nested").toString()));
    }

    @Test
    void 目标非空拒绝() throws Exception {
        Path old = tmp.resolve("old");
        Path target = tmp.resolve("new");
        Files.createDirectories(old);
        Files.createDirectories(target);
        Files.writeString(target.resolve("existing.txt"), "x");
        StorageMigrationService migration = new StorageMigrationService(newService(old));
        assertThrows(IllegalArgumentException.class, () -> migration.start(target.toString()), "目标非空必须拒绝（防覆盖语义被绕过）");
    }

    @Test
    void 迁移中单飞_不允许并发启动() throws Exception {
        Path old = tmp.resolve("old");
        Path target = tmp.resolve("new");
        Files.createDirectories(old);
        // 造足够多的文件让迁移跑一小会儿
        for (int i = 0; i < 200; i++) {
            Files.writeString(old.resolve("f" + i + ".txt"), "data" + i);
        }
        StorageMigrationService migration = new StorageMigrationService(newService(old));
        migration.start(target.toString());
        assertThrows(IllegalStateException.class, () -> migration.start(tmp.resolve("other").toString()),
                "RUNNING 中必须拒绝再次启动");
        // 清理：等迁移结束
        long deadline = System.currentTimeMillis() + 10000;
        while (!"done".equals(migration.status().get("state")) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
    }

    @Test
    void 迁移失败置ERROR且可重试() throws Exception {
        Path old = tmp.resolve("old");
        Files.createDirectories(old);
        Files.writeString(old.resolve("a.txt"), "a");
        StoragePathService paths = newService(old);
        AtomicBoolean fail = new AtomicBoolean(true);
        StorageMigrationService migration = new StorageMigrationService(paths) {
            @Override
            void copyTree(Path src, Path dst) throws IOException {
                if (fail.get()) {
                    throw new IOException("注入拷贝失败");
                }
                super.copyTree(src, dst);
            }
        };
        Path target = tmp.resolve("new");

        migration.start(target.toString());
        long deadline = System.currentTimeMillis() + 5000;
        while (!"error".equals(migration.status().get("state")) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals("error", migration.status().get("state"), "拷贝失败应置 ERROR");
        assertTrue(String.valueOf(migration.status().get("error")).contains("注入拷贝失败"), "失败原因应可查");
        assertEquals(old, paths.root(), "失败不得切根");

        // ERROR 后可重试：同一目标、注入解除后应走完 copy → catchUp → set
        fail.set(false);
        var retried = migration.start(target.toString());
        assertEquals("running", retried.get("state"));
        deadline = System.currentTimeMillis() + 5000;
        while (!"done".equals(migration.status().get("state")) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals("done", migration.status().get("state"), "重试应成功");
        assertEquals(target, paths.root(), "重试成功后切根");
        assertTrue(Files.exists(target.resolve("a.txt")), "重试后文件应完整拷入");
    }

    @Test
    void 系统目录目标拒绝() throws Exception {
        Path old = tmp.resolve("old");
        Files.createDirectories(old);
        StorageMigrationService migration = new StorageMigrationService(newService(old));
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        String systemDir = windows
                ? Path.of(System.getProperty("user.home")).getRoot().resolve("Windows").resolve("himate-mig").toString()
                : "/etc/himate-mig";
        assertThrows(IllegalArgumentException.class, () -> migration.start(systemDir),
                "系统目录必须拒绝（对齐日志目录口径）");
    }

    @Test
    void 迁移窗口内旧根新写入会被补拷_不留在旧根() throws Exception {
        Path old = tmp.resolve("old");
        Files.createDirectories(old);
        Files.writeString(old.resolve("early.txt"), "v1");
        StoragePathService paths = newService(old);
        StorageMigrationService migration = new StorageMigrationService(paths) {
            @Override
            void copyTree(Path src, Path dst) throws IOException {
                super.copyTree(src, dst);
                // 模拟「第一遍拷贝之后才落盘」的旧根新写入（mtime 必然 > startedAt）
                try {
                    Files.writeString(src.resolve("late.txt"), "v2");
                } catch (java.io.IOException ignored) {
                    // 极少数 FS 时机问题不阻塞断言
                }
            }
        };
        Path target = tmp.resolve("new");
        migration.start(target.toString());
        long deadline = System.currentTimeMillis() + 5000;
        while (!"done".equals(migration.status().get("state")) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals("done", migration.status().get("state"));
        assertTrue(Files.exists(target.resolve("late.txt")), "窗口期写入应由第二遍增量补拷带走");
        assertEquals("v2", Files.readString(target.resolve("late.txt")));
        assertTrue(Files.exists(target.resolve("early.txt")));
    }
} 
