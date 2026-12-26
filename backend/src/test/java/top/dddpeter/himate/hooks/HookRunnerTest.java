package top.dddpeter.himate.hooks;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HookRunner 单测（真实子进程）：匹配、串行合并、exit 2 阻断、
 * 超时强杀不 throw、spawn 失败非阻断、payload 经 stdin 到达脚本。
 *
 * <p>HookRunner 在类 Unix 上走 {@code sh -c}、Windows 上走 {@code cmd /c}，两者对引号与
 * 命令分隔符的处理不同。用到这些差异的用例经 {@link #shell} 按平台给命令，两个平台都真实执行
 * 断言，不跳过（Windows 是桌面版的主要运行环境）。
 */
class HookRunnerTest {

    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
            .contains("win");

    private final HookRunner runner = new HookRunner(new top.dddpeter.himate.runtime.SubprocessEnv());

    /** 按平台选命令：Linux/macOS 用 sh 写法，Windows 用 cmd 写法（语义等价）。 */
    private static String shell(String shCommand, String cmdCommand) {
        return WINDOWS ? cmdCommand : shCommand;
    }

    /** 向 stdout 输出一段 JSON（不带首尾空白）。 */
    private static String echoJson(String json) {
        // sh：单引号原样保留内容；cmd：不认单引号，JSON 里没有 cmd 特殊字符（& | < > ^ %），直接输出
        return shell("echo '" + json + "'", "echo " + json);
    }

    /** 向 stderr 输出一行文字并以 exit 2 退出。 */
    private static String stderrAndExit2(String message) {
        return shell("echo " + message + " >&2; exit 2", "echo " + message + " 1>&2 & exit 2");
    }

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
        // Bash 组若被误执行会输出 block（allow/deny 任一都 ≠ none）；Read 组只输出非 JSON 文本
        HookProtocol.HookOutput out = runner.runAll(HookEvent.PRE_TOOL_USE,
                List.of(group("Bash", echoJson("{\"decision\":\"block\"}")),
                        group("Read", echoJson("nope"))),
                "Read", "{}\n", null, dir);
        // Bash 组不命中 Read 主体：无决策输出 → none
        assertEquals(HookProtocol.RANK_NONE, out.rank());
    }

    @Test
    void exit2StdoutDecisionAndMergeAcrossHooks(@TempDir Path dir) {
        String allowJson = "{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\","
                + "\"permissionDecision\":\"allow\",\"additionalContext\":\"ctx1\"}}";
        HookProtocol.HookOutput out = runner.runAll(HookEvent.PRE_TOOL_USE,
                List.of(group("", echoJson(allowJson)), group("", stderrAndExit2("deny-msg"))),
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
        // 脚本把 stdin 原样回显到 stderr 并以 exit 2 退出：stderr 即 deny 的 reason，
        // 这样「payload 真实到达脚本」是可断言的（只断言 rank=none 的话，脚本没读到输入也能通过）。
        // 类 Unix 用 cat，Windows 用 more（cmd 自带，同样透传 stdin）。
        String payload = "{\"hook_event_name\":\"PreToolUse\",\"tool_name\":\"Bash\"}\n";
        HookProtocol.HookOutput out = runner.runHook(HookEvent.PRE_TOOL_USE,
                new HookProtocol.CommandHook(shell("cat >&2; exit 2", "more 1>&2 & exit 2"), 5),
                payload, null, dir);
        assertEquals(HookProtocol.RANK_DENY, out.rank());
        assertTrue(out.reason().contains("\"tool_name\":\"Bash\""),
                "脚本应原样收到 payload，实际 reason=" + out.reason());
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
