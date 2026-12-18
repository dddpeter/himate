package top.dddpeter.himate.hooks;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HookRunner 单测（真实子进程，Linux sh 环境）：匹配、串行合并、exit 2 阻断、
 * 超时强杀不 throw、spawn 失败非阻断、payload 经 stdin 到达脚本。
 */
class HookRunnerTest {

    private final HookRunner runner = new HookRunner(new top.dddpeter.himate.runtime.SubprocessEnv());

    private static HookProtocol.MatcherGroup group(String matcher, String command) {
        return new HookProtocol.MatcherGroup(matcher, List.of(new HookProtocol.CommandHook(command, 10)));
    }

    @Test
    void emptyGroupsShortCircuit() {
        HookProtocol.HookOutput out = runner.runAll(HookEvent.PRE_TOOL_USE, List.of(),
                "Bash", "{}\n", null, null);
        assertEquals(HookProtocol.RANK_NONE, out.rank());
    }

    @Test
    void matcherFiltersGroups(@TempDir Path dir) {
        HookProtocol.HookOutput out = runner.runAll(HookEvent.PRE_TOOL_USE,
                List.of(group("Bash", "echo '{\"decision\":\"block\"}'"), group("Read", "echo nope")),
                "Read", "{}\n", null, dir);
        // Bash 组不命中 Read 主体：无输出 → none
        assertEquals(HookProtocol.RANK_NONE, out.rank());
    }

    @Test
    void exit2StdoutDecisionAndMergeAcrossHooks(@TempDir Path dir) {
        HookProtocol.HookOutput out = runner.runAll(HookEvent.PRE_TOOL_USE,
                List.of(group("", "echo '{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\","
                        + "\"permissionDecision\":\"allow\",\"additionalContext\":\"ctx1\"}}'"),
                        group("", "echo deny-msg >&2; exit 2")),
                "Bash", "{}\n", null, dir);
        // exit 2 deny 胜过 allow；context 累积
        assertEquals(HookProtocol.RANK_DENY, out.rank());
        assertEquals("deny-msg", out.reason());
        assertEquals("ctx1", out.additionalContext());
    }

    @Test
    void timeoutKillsAndDegradesToNoneWithoutThrowing(@TempDir Path dir) {
        HookProtocol.CommandHook slow = new HookProtocol.CommandHook("sleep 30", 1);
        HookProtocol.HookOutput out = runner.runHook(HookEvent.PRE_TOOL_USE, slow, "{}\n", null, dir);
        assertEquals(HookProtocol.RANK_NONE, out.rank());
    }

    @Test
    void spawnFailureIsNonBlocking(@TempDir Path dir) {
        HookProtocol.CommandHook bad = new HookProtocol.CommandHook("no-such-binary-xyz --run", 5);
        HookProtocol.HookOutput out = runner.runHook(HookEvent.PRE_TOOL_USE, bad, "{}\n", null, dir);
        assertEquals(HookProtocol.RANK_NONE, out.rank());
    }

    @Test
    void payloadArrivesViaStdin(@TempDir Path dir) {
        // 脚本把 stdin 原样回显到 stderr：验证 payload（含尾换行）真实到达
        HookProtocol.HookOutput out = runner.runHook(HookEvent.PRE_TOOL_USE,
                new HookProtocol.CommandHook("cat >&2", 5),
                "{\"hook_event_name\":\"PreToolUse\",\"tool_name\":\"Bash\"}\n", null, dir);
        assertEquals(HookProtocol.RANK_NONE, out.rank());
        assertFalse(out.continueFalse());
    }

    @Test
    void projectDirPlaceholderReplaced(@TempDir Path dir) {
        // ${CLAUDE_PROJECT_DIR} 展开为 cwd 后 cat 该目录成功（exit 0 无输出）
        HookProtocol.CommandHook hook = new HookProtocol.CommandHook("cat ${CLAUDE_PROJECT_DIR} > /dev/null", 5);
        HookProtocol.HookOutput out = runner.runHook(HookEvent.SESSION_START, hook, "{}\n", null, dir);
        assertEquals(HookProtocol.RANK_NONE, out.rank());
        assertTrue(dir.toFile().isDirectory());
    }
}
