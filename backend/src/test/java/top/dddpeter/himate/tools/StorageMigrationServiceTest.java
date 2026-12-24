package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.dddpeter.himate.db.SessionMetaStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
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
                // 模拟「第一遍拷贝之后才落盘」的旧根新写入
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

    /**
     * 回归（2026-12-24）：窗口期写入与 startedAt 落在<b>同一毫秒</b>时必须仍然补拷。
     * 旧实现用「源 mtime &gt; startedAt」，同毫秒判不出来 → 文件永久留在旧根。
     * 这里把 late.txt 的 mtime 显式压到和 early.txt 完全一致（即必然 ≤ startedAt 的旧时间），
     * 模拟最坏情况：时间戳完全无法区分「窗口期新写入」。
     */
    @Test
    void 窗口期写入与启动时刻同毫秒也要补拷() throws Exception {
        Path old = tmp.resolve("old");
        Files.createDirectories(old);
        Path early = old.resolve("early.txt");
        Files.writeString(early, "v1");
        Files.setLastModifiedTime(early, FileTime.fromMillis(1_600_000_000_000L));
        StoragePathService paths = newService(old);
        StorageMigrationService migration = new StorageMigrationService(paths) {
            @Override
            void copyTree(Path src, Path dst) throws IOException {
                super.copyTree(src, dst);
                try {
                    Path late = src.resolve("late.txt");
                    Files.writeString(late, "v2");
                    // 关键：把 mtime 设成远古时间——任何基于「mtime > startedAt」的判据都会漏掉它
                    Files.setLastModifiedTime(late, FileTime.fromMillis(1_600_000_000_000L));
                } catch (java.io.IOException ignored) {
                    // 同上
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
        assertTrue(Files.exists(target.resolve("late.txt")),
                "同毫秒（甚至更早 mtime）的窗口期写入也必须补拷——判据不能依赖时间戳先后");
        assertEquals("v2", Files.readString(target.resolve("late.txt")));
    }

    /**
     * 第一遍拷完没再改过的文件不应在第二遍被重复拷贝：
     * 判据是「缺文件 / 大小或 mtime 不一致」，COPY_ATTRIBUTES 让两侧 mtime 相等。
     */
    @Test
    void 未变动文件不会被第二遍重复拷贝() throws Exception {
        Path old = tmp.resolve("old");
        Files.createDirectories(old);
        for (int i = 0; i < 5; i++) {
            Files.writeString(old.resolve("f" + i + ".txt"), "same-" + i);
        }
        StoragePathService paths = newService(old);
        StorageMigrationService migration = new StorageMigrationService(paths);
        Path target = tmp.resolve("new");
        migration.start(target.toString());
        long deadline = System.currentTimeMillis() + 5000;
        while (!"done".equals(migration.status().get("state")) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals("done", migration.status().get("state"));
        // 5 个文件各拷一次，计数不得翻倍
        assertEquals(5, migration.status().get("copiedFiles"));
    }

    /** 拷完之后源文件被改（大小变化）：第二遍应覆盖成最新内容。 */
    @Test
    void 拷完之后源被改会覆盖为新内容() throws Exception {
        Path old = tmp.resolve("old");
        Files.createDirectories(old);
        Path data = old.resolve("data.txt");
        Files.writeString(data, "short");
        StoragePathService paths = newService(old);
        StorageMigrationService migration = new StorageMigrationService(paths) {
            @Override
            void copyTree(Path src, Path dst) throws IOException {
                super.copyTree(src, dst);
                try {
                    // 第一遍已拷「short」，之后源被追加成更长内容
                    Files.writeString(src.resolve("data.txt"), "short-and-longer");
                } catch (java.io.IOException ignored) {
                    // 同上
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
        assertEquals("short-and-longer", Files.readString(target.resolve("data.txt")),
                "第一遍拷了旧版，第二遍必须按大小差异覆盖成最新");
    }
} 
