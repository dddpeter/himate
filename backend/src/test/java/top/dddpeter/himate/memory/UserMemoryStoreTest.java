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
        assertTrue(store.appendMemory("- 用户偏好：中文回复"));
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
        assertTrue(store.appendMemory("- ok"));
        // 再次追加超出剩余空间 → 拒绝
        assertFalse(store.appendMemory("- " + "a".repeat(1024)));
    }

    @Test
    void rewriteReplacesEntireMemory() throws IOException {
        UserMemoryStore store = newStore();
        store.appendMemory("- 旧记忆一");
        store.appendMemory("- 旧记忆二");
        store.writeMemory("- 合并后的记忆");
        assertEquals("- 合并后的记忆", store.readMemory());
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
    void writeCreatesMissingDirectories() throws IOException {
        Path nested = tempDir.resolve("a/b");
        UserMemoryStore store = new UserMemoryStore(nested);
        store.writeUser("# 用户");
        assertTrue(Files.readString(nested.resolve("USER.md"), StandardCharsets.UTF_8).contains("用户"));
    }
}
