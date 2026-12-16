package top.dddpeter.himate.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ProjectMemoryStore 存取测试（@TempDir 隔离）：追加/读取/覆盖写/上限/去重兜底。
 */
class ProjectMemoryStoreTest {

    @TempDir
    Path tempDir;

    private ProjectMemoryStore newStore() {
        return new ProjectMemoryStore(tempDir);
    }

    @Test
    void appendCreatesAgentsDirAndFile() throws IOException {
        ProjectMemoryStore store = newStore();
        assertFalse(store.exists());
        store.append("- 首条项目记忆");
        Path md = tempDir.resolve(".agents/MEMORY.md");
        assertTrue(Files.isRegularFile(md));
        assertTrue(Files.readString(md).contains("首条项目记忆"));
        assertTrue(store.read().startsWith("# 项目记忆"));
    }

    @Test
    void readMissingReturnsEmpty() {
        assertEquals("", newStore().read());
    }

    @Test
    void writeReplacesContentAndRejectsOversize() throws IOException {
        ProjectMemoryStore store = newStore();
        store.append("- 旧条目");
        store.write("- 精简后");
        assertEquals("- 精简后", store.read());
        assertThrows(IOException.class, () -> store.write("x".repeat(ProjectMemoryStore.MAX_MEMORY_BYTES + 1)));
    }

    @Test
    void appendAutoCompactsDuplicatesNearCap() throws IOException {
        ProjectMemoryStore store = newStore();
        // 近上限：长条目 + 150 条重复短条目；再追加触发超限 → 自动去重后写入
        String longEntry = "- 固定项：" + "a".repeat(14000);
        StringBuilder near = new StringBuilder("# 项目记忆\n\n").append(longEntry).append('\n');
        for (int i = 0; i < 150; i++) {
            near.append("- 重复条目\n");
        }
        store.write(near.toString());
        UserMemoryStore.AppendOutcome outcome = store.append("- " + "a".repeat(200));
        assertTrue(outcome.ok());
        assertTrue(outcome.autoCompacted());
        String content = store.read();
        assertEquals(1, content.split("- 重复条目", -1).length - 1, "重复条目应只保留一个");
        assertTrue(content.contains("a".repeat(200)));
    }

    // ==================== readAll 多文件聚合 ====================

    @Test
    void readAllAggregatesMdFilesExcludesReadmeAndSubdirs() throws IOException {
        ProjectMemoryStore store = newStore();
        Files.createDirectories(tempDir.resolve(".agents/sub"));
        Files.writeString(tempDir.resolve(".agents/MEMORY.md"), "默认记忆");
        Files.writeString(tempDir.resolve(".agents/ENV.md"), "环境事实");
        Files.writeString(tempDir.resolve(".agents/README.md"), "目录说明");
        Files.writeString(tempDir.resolve(".agents/notes.txt"), "非 md 不收");
        Files.writeString(tempDir.resolve(".agents/sub/NESTED.md"), "子目录不收");
        var all = store.readAll();
        assertEquals(2, all.size());
        assertEquals("环境事实", all.get("ENV.md"));
        assertEquals("默认记忆", all.get("MEMORY.md"));
        // 文件名升序
        assertEquals(List.of("ENV.md", "MEMORY.md"), List.copyOf(all.keySet()));
    }

    @Test
    void readAllSkipsOversizeAndBlankFiles() throws IOException {
        ProjectMemoryStore store = newStore();
        Files.createDirectories(tempDir.resolve(".agents"));
        Files.writeString(tempDir.resolve(".agents/big.md"), "x".repeat(ProjectMemoryStore.MAX_FILE_BYTES + 1));
        Files.writeString(tempDir.resolve(".agents/blank.md"), "   \n  ");
        Files.writeString(tempDir.resolve(".agents/ok.md"), "正常记忆");
        var all = store.readAll();
        assertEquals(1, all.size());
        assertEquals("正常记忆", all.get("ok.md"));
    }

    @Test
    void readAllEmptyWhenNoAgentsDir() {
        assertTrue(newStore().readAll().isEmpty());
    }
}
