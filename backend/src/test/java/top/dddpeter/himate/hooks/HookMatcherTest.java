package top.dddpeter.himate.hooks;

import org.junit.jupiter.api.Test;

import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HookMatcher 单测：全匹配、字面量交替（CC 口径）、正则整体匹配、坏正则降级永不匹配。
 */
class HookMatcherTest {

    @Test
    void emptyAndStarMatchEverything() {
        assertTrue(HookMatcher.compile("").test("Bash"));
        assertTrue(HookMatcher.compile("*").test(null));
        assertTrue(HookMatcher.compile(null).test("anything"));
    }

    @Test
    void literalAlternationIsExactSetMatch() {
        Predicate<String> p = HookMatcher.compile("Bash|Read|Edit");
        assertTrue(p.test("Bash"));
        assertTrue(p.test("Edit"));
        assertFalse(p.test("Bashx"));
        assertFalse(p.test("bash")); // 大小写敏感（CC 口径）
        assertFalse(p.test(null));
    }

    @Test
    void regexFormIsWholeMatch() {
        Predicate<String> p = HookMatcher.compile("mcp__.*");
        assertTrue(p.test("mcp__github"));
        assertFalse(p.test("mcp_github"));
        assertTrue(HookMatcher.compile("Write.*").test("WriteFile"));
        assertFalse(HookMatcher.compile("Write.*").test("xWriteFile"));
    }

    @Test
    void invalidRegexNeverMatches() {
        Predicate<String> p = HookMatcher.compile("Bash(");
        assertFalse(p.test("Bash("));
        assertFalse(p.test("anything"));
    }
}
