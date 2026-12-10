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
        // 软水位之下无用量预告
        assertFalse(tools.saveMemory("- 另一条").contains("用量"));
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
    void saveMemoryWarnsAtSoftWatermark() throws IOException {
        UserMemoryTools tools = newTools();
        UserMemoryStore store = new UserMemoryStore(tempDir);
        // 预填到 85%（软水位 80% 之上、上限之下）
        char[] bulk = new char[UserMemoryStore.MAX_MEMORY_BYTES * 85 / 100];
        java.util.Arrays.fill(bulk, 'a');
        store.writeMemory(new String(bulk));
        String out = tools.saveMemory("- 新条目");
        assertTrue(out.startsWith("已写入长期记忆"), out);
        assertTrue(out.contains("85%"), out);
        assertTrue(out.contains("建议"), out);
        assertTrue(store.readMemory().contains("- 新条目"), "软水位应仍可写入");
    }

    @Test
    void saveMemoryAutoCompactsDuplicatesNearCap() throws IOException {
        UserMemoryTools tools = newTools();
        UserMemoryStore store = new UserMemoryStore(tempDir);
        // 构造近上限内容：长条目 14011 字节 + 150 × 15 字节重复短条目；追加 202 字节触发超限 → 自动去重后写入
        String longEntry = "- 固定项：" + "a".repeat(14000);
        StringBuilder near = new StringBuilder("# 长期记忆\n\n").append(longEntry).append('\n');
        for (int i = 0; i < 150; i++) {
            near.append("- 重复条目").append('\n');
        }
        store.writeMemory(near.toString());
        String out = tools.saveMemory("- " + "a".repeat(200));
        assertTrue(out.startsWith("已写入长期记忆"), out);
        assertTrue(out.contains("自动合并"), out);
        String content = store.readMemory();
        assertTrue(content.contains("固定项"));
        assertEquals(1, content.split("- 重复条目", -1).length - 1, "重复条目应只保留一个");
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
