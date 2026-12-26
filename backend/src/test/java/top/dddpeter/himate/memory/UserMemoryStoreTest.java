package top.dddpeter.himate.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * UserMemoryStore 读写、追加与大小上限测试（@TempDir 隔离，不碰真实 ~/.himate）。
 */
class UserMemoryStoreTest {

    @TempDir
    Path tempDir;

    private UserMemoryStore newStore() {
        return new UserMemoryStore(tempDir);
    }

    @Test
    void missingFilesReadEmptyAndNotExist() {
        UserMemoryStore store = newStore();
        assertFalse(store.userExists());
        assertFalse(store.memoryExists());
        assertEquals("", store.readUser());
        assertEquals("", store.readMemory());
    }

    @Test
    void writeAndReadUser() throws IOException {
        UserMemoryStore store = newStore();
        store.writeUser("# 用户\n\n- 称呼：小彼\n");
        assertTrue(store.userExists());
        assertEquals("# 用户\n\n- 称呼：小彼", store.readUser());
    }

    @Test
    void appendMemoryCreatesFileWithHeader() throws IOException {
        UserMemoryStore store = newStore();
        UserMemoryStore.AppendOutcome out = store.appendMemory("- 用户偏好：中文回复");
        assertTrue(out.ok());
        assertTrue(out.usagePercent() < UserMemoryStore.SOFT_WATERMARK_PERCENT);
        assertTrue(store.memoryExists());
        String content = store.readMemory();
        assertTrue(content.startsWith("# 长期记忆"));
        assertTrue(content.contains("- 用户偏好：中文回复"));
    }

    @Test
    void appendRejectsWhenOverCap() throws IOException {
        UserMemoryStore store = newStore();
        // 预填接近上限（16KB）的单字节内容（中文字符 UTF-8 占 3 字节，不能用）
        char[] bulk = new char[UserMemoryStore.MAX_MEMORY_BYTES - 512];
        java.util.Arrays.fill(bulk, 'a');
        store.writeMemory(new String(bulk));
        // 追加 512 字节以内的条目可以成功
        assertTrue(store.appendMemory("- ok").ok());
        // 再次追加超出剩余空间（无重复可去）→ 拒绝
        UserMemoryStore.AppendOutcome rejected = store.appendMemory("- " + "a".repeat(1024));
        assertFalse(rejected.ok());
        assertEquals(100, rejected.usagePercent());
        assertFalse(rejected.autoCompacted());
    }

    @Test
    void rewriteReplacesEntireMemory() throws IOException {
        UserMemoryStore store = newStore();
        store.appendMemory("- 旧记忆一");
        store.appendMemory("- 旧记忆二");
        store.writeMemory("- 合并后的记忆");
        assertEquals("- 合并后的记忆", store.readMemory());
        // 覆盖前备份：旧内容应留有 .bak-* 备份可回捞
        try (var stream = Files.list(tempDir)) {
            assertTrue(stream.anyMatch(p -> p.getFileName().toString().startsWith("MEMORY.md.bak-")),
                    "覆盖前应生成备份");
        }
    }

    @Test
    void rewriteRejectsOverCap() {
        UserMemoryStore store = newStore();
        assertThrows(IOException.class,
                () -> store.writeUser("a".repeat(UserMemoryStore.MAX_USER_BYTES + 1)),
                "USER.md 覆盖写必须受大小上限约束");
        assertThrows(IOException.class,
                () -> store.writeMemory("a".repeat(UserMemoryStore.MAX_MEMORY_BYTES + 1)),
                "MEMORY.md 覆盖写必须受大小上限约束");
    }

    @Test
    void appendAutoCompactsDuplicatesWhenOverCap() throws IOException {
        UserMemoryStore store = newStore();
        // 总量 ≤ 16KB 可写入，但追加后超限：长条目 14011 字节 + 150 × 15 字节重复短条目
        StringBuilder near = new StringBuilder("# 长期记忆\n\n");
        near.append("- 固定项：").append("a".repeat(14000)).append('\n');
        for (int i = 0; i < 150; i++) {
            near.append("- 重复条目").append('\n');
        }
        store.writeMemory(near.toString());
        // 追加 202 字节使直接写入超限 → 自动去重（合并重复短条目）后写入成功
        UserMemoryStore.AppendOutcome out = store.appendMemory("- " + "a".repeat(200));
        assertTrue(out.ok());
        assertTrue(out.autoCompacted());
        assertTrue(out.usagePercent() >= UserMemoryStore.SOFT_WATERMARK_PERCENT);
        String content = store.readMemory();
        assertTrue(content.contains("固定项"));
        assertEquals(1, content.split("- 重复条目", -1).length - 1);
    }

    @Test
    void dedupeExactPreservesUniqueEntries() {
        // 真精确去重（2026-12-10 评审 P2）：整条内容一致才合并——首行相同但正文不同的条目全保留，不丢信息；
        // 完全重复的条目只留一份；不同条目互不干扰
        String content = "# 长期记忆\n\n- 条目甲\n基础信息\n- 条目甲\n基础信息\n补充说明\n- 条目甲\n基础信息\n- 条目乙：另一内容";
        String deduped = UserMemoryStore.dedupeExact(content);
        assertTrue(deduped.contains("补充说明"), "首行相同但正文不同的条目不合并");
        assertEquals(2, deduped.split("- 条目甲", -1).length - 1, "首行相同、内容不同的两条都保留");
        assertTrue(deduped.contains("条目乙"));
        assertTrue(deduped.startsWith("# 长期记忆"));
        // 完全重复的条目只留一份
        String dup = "# 长期记忆\n\n- 重复项\n- 重复项\n- 其他";
        assertEquals(1, UserMemoryStore.dedupeExact(dup).split("- 重复项", -1).length - 1);
    }

    @Test
    void writeCreatesMissingDirectories() throws IOException {
        Path nested = tempDir.resolve("a/b");
        UserMemoryStore store = new UserMemoryStore(nested);
        store.writeUser("# 用户");
        assertTrue(Files.readString(nested.resolve("USER.md"), StandardCharsets.UTF_8).contains("用户"));
    }
}
