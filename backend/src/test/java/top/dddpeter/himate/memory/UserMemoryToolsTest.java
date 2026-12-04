package top.dddpeter.himate.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * UserMemoryTools 文案与降级行为测试（@TempDir 隔离，不碰真实 ~/.himate）。
 */
class UserMemoryToolsTest {

    @TempDir
    Path tempDir;

    private UserMemoryTools newTools() {
        return new UserMemoryTools(new UserMemoryStore(tempDir));
    }

    @Test
    void saveUserProfileWritesStore() throws IOException {
        UserMemoryTools tools = newTools();
        assertEquals("已保存用户画像（USER.md）。", tools.saveUserProfile("# 用户\n- 称呼：小彼"));
        UserMemoryStore store = new UserMemoryStore(tempDir);
        assertTrue(store.userExists());
        assertTrue(store.readUser().contains("小彼"));
    }

    @Test
    void saveUserProfileRejectsBlankAndOversize() {
        UserMemoryTools tools = newTools();
        assertEquals("内容为空，未保存。", tools.saveUserProfile("  "));
        assertTrue(tools.saveUserProfile("x".repeat(UserMemoryStore.MAX_USER_BYTES + 1)).contains("过长"));
    }

    @Test
    void saveMemoryAppendsAndReportsCap() throws IOException {
        UserMemoryTools tools = newTools();
        assertEquals("已写入长期记忆（MEMORY.md）。", tools.saveMemory("- 偏好中文"));
        // 填满记忆文件后追加 → 提示精简合并（单字节字符填充，中文 UTF-8 占 3 字节）
        UserMemoryStore store = new UserMemoryStore(tempDir);
        char[] bulk = new char[UserMemoryStore.MAX_MEMORY_BYTES];
        java.util.Arrays.fill(bulk, 'a');
        store.writeMemory(new String(bulk));
        String out = tools.saveMemory("- 新条目");
        assertTrue(out.contains("上限"));
        assertTrue(out.contains("rewriteMemory"));
    }

    @Test
    void rewriteMemoryReplacesAndRejectsOversize() throws IOException {
        UserMemoryTools tools = newTools();
        tools.saveMemory("- 旧条目");
        assertEquals("已重写长期记忆（MEMORY.md）。", tools.rewriteMemory("- 精简后"));
        UserMemoryStore store = new UserMemoryStore(tempDir);
        assertEquals("- 精简后", store.readMemory());
        assertTrue(tools.rewriteMemory("x".repeat(UserMemoryStore.MAX_MEMORY_BYTES + 1)).contains("超上限"));
    }
}
