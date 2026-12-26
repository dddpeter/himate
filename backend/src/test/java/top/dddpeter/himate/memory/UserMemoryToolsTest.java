package top.dddpeter.himate.memory;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * UserMemoryTools 文案、降级与会话→项目路由测试（@TempDir 隔离，不碰真实 ~/.himate）。
 * ProjectStore 用 Mockito 桩：projectOfSession 返回 null = 未归属项目（用户级路由），
 * 返回带主目录的 Project = 项目级路由（.agents/MEMORY.md）。
 */
class UserMemoryToolsTest {

    @TempDir
    Path tempDir;

    private UserMemoryTools newTools() {
        return new UserMemoryTools(new UserMemoryStore(tempDir), mock(top.dddpeter.himate.db.ProjectStore.class));
    }

    /** 项目会话桩：sessionId → 主目录在 tempDir/proj 的项目。 */
    private top.dddpeter.himate.db.ProjectStore projectStoreReturning(String sessionId, Path dir) {
        top.dddpeter.himate.db.ProjectStore projects = mock(top.dddpeter.himate.db.ProjectStore.class);
        when(projects.projectOfSession(sessionId)).thenReturn(new top.dddpeter.himate.db.ProjectStore.Project(
                "p1", "proj", List.of(dir.toString()), Map.of(), 0L, 0L));
        return projects;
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
        assertEquals("已写入长期记忆（MEMORY.md）。", tools.saveMemory("- 偏好中文", "sess-1"));
        // 软水位之下无用量预告
        assertFalse(tools.saveMemory("- 另一条", "sess-1").contains("用量"));
        // 填满记忆文件后追加 → 提示精简合并（单字节字符填充，中文 UTF-8 占 3 字节）
        UserMemoryStore store = new UserMemoryStore(tempDir);
        char[] bulk = new char[UserMemoryStore.MAX_MEMORY_BYTES];
        java.util.Arrays.fill(bulk, 'a');
        store.writeMemory(new String(bulk));
        String out = tools.saveMemory("- 新条目", "sess-1");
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
        String out = tools.saveMemory("- 新条目", "sess-1");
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
        String out = tools.saveMemory("- " + "a".repeat(200), "sess-1");
        assertTrue(out.startsWith("已写入长期记忆"), out);
        assertTrue(out.contains("自动合并"), out);
        String content = store.readMemory();
        assertTrue(content.contains("固定项"));
        assertEquals(1, content.split("- 重复条目", -1).length - 1, "重复条目应只保留一个");
    }

    @Test
    void rewriteMemoryReplacesAndRejectsOversize() throws IOException {
        UserMemoryTools tools = newTools();
        tools.saveMemory("- 旧条目", "sess-1");
        assertEquals("已重写长期记忆（MEMORY.md）。", tools.rewriteMemory("- 精简后", "sess-1"));
        UserMemoryStore store = new UserMemoryStore(tempDir);
        assertEquals("- 精简后", store.readMemory());
        assertTrue(tools.rewriteMemory("x".repeat(UserMemoryStore.MAX_MEMORY_BYTES + 1), "sess-1").contains("超上限"));
    }

    // ==================== 项目路由 ====================

    @Test
    void saveMemoryRoutesToProjectMemoryWhenSessionHasProject() throws IOException {
        Path projDir = tempDir.resolve("proj");
        Files.createDirectories(projDir);
        UserMemoryTools tools = new UserMemoryTools(new UserMemoryStore(tempDir), projectStoreReturning("s-proj", projDir));
        String out = tools.saveMemory("- 本项目用 JDK 21 编译", "s-proj");
        assertTrue(out.startsWith("已写入项目记忆"), out);
        assertTrue(out.contains(".agents"), out);
        // 项目文件落位、用户级未被误写
        Path projectMd = projDir.resolve(".agents/MEMORY.md");
        assertTrue(Files.isRegularFile(projectMd));
        assertTrue(Files.readString(projectMd).contains("JDK 21"));
        assertFalse(Files.exists(tempDir.resolve("MEMORY.md")), "项目会话不应写用户级 MEMORY.md");
    }

    @Test
    void rewriteMemoryRoutesToProjectMemory() throws IOException {
        Path projDir = tempDir.resolve("proj");
        Files.createDirectories(projDir);
        UserMemoryTools tools = new UserMemoryTools(new UserMemoryStore(tempDir), projectStoreReturning("s-proj", projDir));
        tools.saveMemory("- 旧事实", "s-proj");
        assertEquals("已重写项目记忆（" + projDir.resolve(".agents/MEMORY.md") + "）。",
                tools.rewriteMemory("- 新事实", "s-proj"));
        assertTrue(Files.readString(projDir.resolve(".agents/MEMORY.md")).contains("新事实"));
        assertFalse(Files.readString(projDir.resolve(".agents/MEMORY.md")).contains("旧事实"));
        assertFalse(Files.exists(tempDir.resolve("MEMORY.md")), "重写不得溢出到用户级");
    }

    // ==================== 路由防呆校验（2026-12-25 覆盖事故） ====================

    /** 项目会话里传用户级内容（首行 # 长期记忆）→ 拒绝，不落盘。 */
    @Test
    void rewriteRejectsUserMemoryContentInProjectSession() throws IOException {
        Path projDir = tempDir.resolve("proj");
        Files.createDirectories(projDir);
        UserMemoryTools tools = new UserMemoryTools(new UserMemoryStore(tempDir), projectStoreReturning("s-x", projDir));
        tools.saveMemory("- 项目原有事实", "s-x");
        String out = tools.rewriteMemory("# 长期记忆\n- 用户级内容", "s-x");
        assertTrue(out.contains("拒绝重写"), "应被防呆拦下: " + out);
        assertTrue(Files.readString(projDir.resolve(".agents/MEMORY.md")).contains("项目原有事实"),
                "项目记忆不得被覆盖");
    }

    /** 未归属项目的会话传项目记忆内容 → 拒绝。 */
    @Test
    void rewriteRejectsProjectMemoryContentInUserSession() throws IOException {
        UserMemoryTools tools = newTools();
        String out = tools.rewriteMemory("# 项目记忆\n- 项目内容", "sess-1");
        assertTrue(out.contains("拒绝重写"), "应被防呆拦下: " + out);
        assertFalse(Files.exists(tempDir.resolve("MEMORY.md")), "用户级不得被写入");
    }

    /** 无标题内容视为新建口径，放行（与既有用例口径一致）。 */
    @Test
    void rewriteAllowsContentWithoutHeading() throws IOException {
        UserMemoryTools tools = newTools();
        assertEquals("已重写长期记忆（MEMORY.md）。", tools.rewriteMemory("- 无标题的新内容", "sess-1"));
    }

    @Test
    void routingFallsBackToUserWhenProjectDirMissing() throws IOException {
        // 项目主目录已删（磁盘上不存在）：回落用户级，不产生幽灵目录
        Path gone = tempDir.resolve("gone");
        UserMemoryTools tools = new UserMemoryTools(new UserMemoryStore(tempDir), projectStoreReturning("s-gone", gone));
        String out = tools.saveMemory("- 条目", "s-gone");
        assertTrue(out.startsWith("已写入长期记忆"), out);
        assertTrue(Files.exists(tempDir.resolve("MEMORY.md")));
        assertFalse(Files.exists(gone), "目录不存在时不得自动创建项目目录");
    }

    @Test
    void recallProjectMemoryReturnsContentAndFallbacks() throws IOException {
        Path projDir = tempDir.resolve("proj");
        Files.createDirectories(projDir);
        UserMemoryTools tools = new UserMemoryTools(new UserMemoryStore(tempDir), projectStoreReturning("s-proj", projDir));
        // 未归属项目 / 文件缺失
        assertTrue(newTools().recallProjectMemory("sess-1").contains("未归属项目"));
        assertTrue(tools.recallProjectMemory("s-proj").contains("尚无项目记忆"));
        // 有内容返回全文
        tools.saveMemory("- 关键决策 A", "s-proj");
        assertTrue(tools.recallProjectMemory("s-proj").contains("关键决策 A"));
    }
}
