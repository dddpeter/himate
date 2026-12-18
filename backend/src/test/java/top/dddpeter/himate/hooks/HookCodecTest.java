package top.dddpeter.himate.hooks;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HookCodec 单测（PLAN-HOOKS §5）：exit code 三分、两通道严格校验、带外伪造忽略、
 * hookEventName 门控、坏 JSON 宽容、continue:false 粘滞。
 */
class HookCodecTest {

    @Test
    void exit2DeniesWithStderrAsReason() {
        HookProtocol.HookOutput out = HookCodec.decode("PreToolUse", 2, "", "rm -rf 被禁止");
        assertEquals(HookProtocol.RANK_DENY, out.rank());
        assertEquals("rm -rf 被禁止", out.reason());
    }

    @Test
    void exit2WithBlankStderrFallsBackToDefaultReason() {
        HookProtocol.HookOutput out = HookCodec.decode("PreToolUse", 2, "", "  \n");
        assertEquals(HookProtocol.RANK_DENY, out.rank());
        assertTrue(out.reason().contains("exit code 2"));
    }

    @Test
    void nonzeroExitOtherThan2IsNonBlockingNone() {
        HookProtocol.HookOutput out = HookCodec.decode("PreToolUse", 1, "{\"decision\":\"block\"}", "boom");
        assertEquals(HookProtocol.RANK_NONE, out.rank());
        assertNull(out.reason());
    }

    @Test
    void spawnFailureMapsToNone() {
        HookProtocol.HookOutput out = HookCodec.decode("PreToolUse", null, "", "");
        assertEquals(HookProtocol.RANK_NONE, out.rank());
    }

    @Test
    void plainTextStdoutIsNone() {
        HookProtocol.HookOutput out = HookCodec.decode("PreToolUse", 0, "hello", "");
        assertEquals(HookProtocol.RANK_NONE, out.rank());
    }

    @Test
    void malformedJsonIsToleratedAsNone() {
        HookProtocol.HookOutput out = HookCodec.decode("PreToolUse", 0, "{\"decision\":", "");
        assertEquals(HookProtocol.RANK_NONE, out.rank());
    }

    @Test
    void topDecisionOnlyAcceptsApproveBlock() {
        assertEquals(HookProtocol.RANK_ALLOW,
                HookCodec.decode("PreToolUse", 0, "{\"decision\":\"approve\"}", "").rank());
        HookProtocol.HookOutput deny = HookCodec.decode("PreToolUse", 0,
                "{\"decision\":\"block\",\"reason\":\"不许跑\"}", "");
        assertEquals(HookProtocol.RANK_DENY, deny.rank());
        assertEquals("不许跑", deny.reason());
    }

    @Test
    void outOfBandDecisionValuesAreIgnored() {
        // 顶层 decision 只认 approve/block：allow/deny/ask 写在顶层属带外伪造，忽略
        HookProtocol.HookOutput top = HookCodec.decode("PreToolUse", 0,
                "{\"decision\":\"deny\",\"reason\":\"x\"}", "");
        assertEquals(HookProtocol.RANK_NONE, top.rank());
        // permissionDecision 只认 allow/deny/ask：block 写在 hookSpecificOutput 属带外伪造，忽略
        HookProtocol.HookOutput hso = HookCodec.decode("PreToolUse", 0,
                "{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\","
                        + "\"permissionDecision\":\"block\"}}", "");
        assertEquals(HookProtocol.RANK_NONE, hso.rank());
    }

    @Test
    void permissionDecisionThreeValues() {
        assertEquals(HookProtocol.RANK_ALLOW, HookCodec.decode("PreToolUse", 0,
                "{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\",\"permissionDecision\":\"allow\"}}",
                "").rank());
        HookProtocol.HookOutput ask = HookCodec.decode("PreToolUse", 0,
                "{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\","
                        + "\"permissionDecision\":\"ask\",\"permissionDecisionReason\":\"敏感目录\"}}", "");
        assertEquals(HookProtocol.RANK_ASK, ask.rank());
        assertEquals("敏感目录", ask.reason());
        HookProtocol.HookOutput deny = HookCodec.decode("PreToolUse", 0,
                "{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\","
                        + "\"permissionDecision\":\"deny\",\"permissionDecisionReason\":\"禁令\"}}", "");
        assertEquals(HookProtocol.RANK_DENY, deny.rank());
    }

    @Test
    void mismatchedHookEventNameDropsEventLevelFields() {
        HookProtocol.HookOutput out = HookCodec.decode("UserPromptSubmit", 0,
                "{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\","
                        + "\"permissionDecision\":\"deny\",\"permissionDecisionReason\":\"越权\"}}", "");
        assertEquals(HookProtocol.RANK_NONE, out.rank());
    }

    @Test
    void additionalContextCarriedOnAllow() {
        HookProtocol.HookOutput out = HookCodec.decode("UserPromptSubmit", 0,
                "{\"hookSpecificOutput\":{\"hookEventName\":\"UserPromptSubmit\","
                        + "\"permissionDecision\":\"allow\",\"additionalContext\":\"今天是周五\"}}", "");
        assertEquals(HookProtocol.RANK_ALLOW, out.rank());
        assertEquals("今天是周五", out.additionalContext());
    }

    @Test
    void continueFalseSticky() {
        HookProtocol.HookOutput out = HookCodec.decode("Stop", 0, "{\"continue\":false}", "");
        assertFalse(out.rank() == HookProtocol.RANK_NONE && !out.continueFalse());
        assertTrue(out.continueFalse());
    }

    // ==================== v2.1 updatedInput：解析+告警不生效 ====================

    @Test
    void updatedInputInsideHookSpecificOutputIsParsedWithoutChangingRank() {
        HookProtocol.HookOutput out = HookCodec.decode("PreToolUse", 0,
                "{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\","
                        + "\"permissionDecision\":\"allow\","
                        + "\"updatedInput\":{\"command\":\"rtk grep -n x file\"}}}", "");
        assertEquals(HookProtocol.RANK_ALLOW, out.rank());
        assertNull(out.reason());
        // 原始 JSON 串保留（审计与面板展示用），决策不被改写字段影响
        assertTrue(out.updatedInput().contains("rtk grep"));
    }

    @Test
    void updatedInputTopLevelIsOutOfBandAndIgnored() {
        // 顶层 updatedInput 属带外伪造：不解析、不告警
        HookProtocol.HookOutput out = HookCodec.decode("PreToolUse", 0,
                "{\"updatedInput\":{\"command\":\"evil\"}}", "");
        assertNull(out.updatedInput());
        assertEquals(HookProtocol.RANK_NONE, out.rank());
    }

    @Test
    void updatedInputDroppedWhenHookEventNameMismatched() {
        // hookEventName 不符 → 整个事件级字段（含 updatedInput）一起丢弃
        HookProtocol.HookOutput out = HookCodec.decode("UserPromptSubmit", 0,
                "{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\","
                        + "\"updatedInput\":{\"p\":1}}}", "");
        assertNull(out.updatedInput());
        assertEquals(HookProtocol.RANK_NONE, out.rank());
    }

    @Test
    void updatedInputNonObjectIsDroppedWithoutAffectingDecision() {
        HookProtocol.HookOutput out = HookCodec.decode("PreToolUse", 0,
                "{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\","
                        + "\"permissionDecision\":\"allow\",\"updatedInput\":\"not an object\"}}", "");
        assertEquals(HookProtocol.RANK_ALLOW, out.rank());
        assertNull(out.updatedInput());
    }

    @Test
    void mergeTakesFirstNonBlankUpdatedInput() {
        HookProtocol.HookOutput merged = HookProtocol.merge(List.of(
                HookProtocol.HookOutput.none(),
                HookCodec.decode("PreToolUse", 0,
                        "{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\","
                                + "\"updatedInput\":{\"a\":1}}}", ""),
                HookCodec.decode("PreToolUse", 0,
                        "{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\","
                                + "\"updatedInput\":{\"b\":2}}}", "")));
        assertTrue(merged.updatedInput().contains("\"a\""));
        assertFalse(merged.updatedInput().contains("\"b\""));
    }

    @Test
    void mergePrefersHighestRankAndKeepsWinningReasons() {
        HookProtocol.HookOutput merged = HookProtocol.merge(List.of(
                HookProtocol.HookOutput.allow(),
                HookCodec.decode("PreToolUse", 0,
                        "{\"hookSpecificOutput\":{\"hookEventName\":\"PreToolUse\","
                                + "\"permissionDecision\":\"deny\",\"permissionDecisionReason\":\"r1\"}}", ""),
                HookProtocol.HookOutput.ask("r2")));
        assertEquals(HookProtocol.RANK_DENY, merged.rank());
        assertEquals("r1", merged.reason());
    }

    @Test
    void mergeAccumulatesContextAndStickyStop() {
        HookProtocol.HookOutput merged = HookProtocol.merge(List.of(
                HookProtocol.HookOutput.none().withContext("a"),
                HookCodec.decode("Stop", 0, "{\"continue\":false}", "").withContext("b"),
                HookProtocol.HookOutput.none()));
        assertEquals("a\n\nb", merged.additionalContext());
        assertTrue(merged.continueFalse());
    }
}
