package top.dddpeter.himate.hooks;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HookRegistry 单测：两级配置合并、事件名归一、非 command 跳过、坏文件降级 0 hook、
 * 热重载原子替换。
 */
class HookRegistryTest {

    private static final String CONFIG = """
            {
              "PreToolUse": [
                {"matcher": "Bash|executeCommand", "hooks": [
                  {"type": "command", "command": "echo deny", "timeout": 5}
                ]},
                {"hooks": [{"type": "command", "command": "echo all"}]}
              ],
              "userpromptsubmit": [
                {"hooks": [{"type": "command", "command": "cat"}]}
              ]
            }
            """;

    @Test
    void loadsMergesTwoLevelsAndNormalizesEventNames(@TempDir Path dir) throws Exception {
        Path user = dir.resolve("user.json");
        Path project = dir.resolve("project.json");
        Files.writeString(user, CONFIG);
        Files.writeString(project, "{\"PostToolUse\":[{\"hooks\":["
                + "{\"type\":\"command\",\"command\":\"echo audit\"}]}]}");
        HookRegistry registry = new HookRegistry(new ObjectMapper(), user, project);
        registry.reload();

        assertTrue(registry.hasHooks());
        assertEquals(3, registry.eventCount());
        // 事件名归一：小写下划线形式命中官方名
        assertEquals(2, registry.groupsFor(HookEvent.PRE_TOOL_USE).size());
        assertEquals(1, registry.groupsFor(HookEvent.USER_PROMPT_SUBMIT).size());
        assertEquals(1, registry.groupsFor(HookEvent.POST_TOOL_USE).size());
        assertEquals(0, registry.groupsFor(HookEvent.STOP).size());
        // hook 数：PreToolUse 2 + UserPromptSubmit 1 + PostToolUse 1 = 4
        assertEquals(4, registry.hookCount());
        assertNull(registry.lastError());
    }

    @Test
    void unsupportedEventAndNonCommandHookAreSkippedWithWarning(@TempDir Path dir) throws Exception {
        Path user = dir.resolve("user.json");
        Files.writeString(user, "{\"Notification\":[{\"hooks\":[{\"type\":\"command\","
                + "\"command\":\"echo x\"}]}], \"Stop\":[{\"hooks\":[{\"type\":\"http\",\"url\":\"http://x\"}]}]}");
        HookRegistry registry = new HookRegistry(new ObjectMapper(), user, dir.resolve("none.json"));
        registry.reload();

        assertEquals(0, registry.hookCount());
        assertTrue(registry.lastError() != null && registry.lastError().contains("不受支持"));
    }

    @Test
    void missingAndBrokenConfigDegradeToZeroHooks(@TempDir Path dir) throws Exception {
        Path broken = dir.resolve("broken.json");
        Files.writeString(broken, "{not json");
        HookRegistry registry = new HookRegistry(new ObjectMapper(), broken, dir.resolve("absent.json"));
        registry.reload();

        assertFalse(registry.hasHooks());
        assertEquals(0, registry.hookCount());
        assertTrue(registry.lastError() != null);
        // agent 照常启动语义：reload 不抛、快照仍可用
        assertEquals(List.of(), registry.groupsFor(HookEvent.PRE_TOOL_USE));
    }

    @Test
    void reloadReplacesSnapshotAtomically(@TempDir Path dir) throws Exception {
        Path user = dir.resolve("user.json");
        Files.writeString(user, CONFIG);
        HookRegistry registry = new HookRegistry(new ObjectMapper(), user, dir.resolve("none.json"));
        registry.reload();
        assertEquals(3, registry.hookCount());

        Files.writeString(user, "{}");
        registry.reload();
        assertEquals(0, registry.hookCount());
        assertFalse(registry.hasHooks());
    }

    @Test
    void canonicalEventMapIsCaseAndUnderscoreInsensitive() {
        assertEquals(HookEvent.PRE_TOOL_USE, HookRegistry.canonicalEventForTest("PreToolUse"));
        assertEquals(HookEvent.PRE_TOOL_USE, HookRegistry.canonicalEventForTest("pre_tool_use"));
        assertEquals(HookEvent.USER_PROMPT_SUBMIT, HookRegistry.canonicalEventForTest("UserPromptSubmit"));
        assertNull(HookRegistry.canonicalEventForTest("Notification"));
        assertNull(HookRegistry.canonicalEventForTest(null));
    }
}
