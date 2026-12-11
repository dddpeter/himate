package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.dddpeter.himate.db.SessionMetaStore;

import java.nio.file.Files;
import java.nio.file.Path;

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
}
