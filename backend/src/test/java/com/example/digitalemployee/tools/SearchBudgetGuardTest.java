package com.example.digitalemployee.tools;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SearchBudgetGuard 单测（Hello-Agents 4.2.3：循环硬终止）。
 */
class SearchBudgetGuardTest {

    private static ToolExecutionRequest searchReq(String query) {
        return ToolExecutionRequest.builder()
                .name("searchWeb")
                .arguments("{\"arg0\":\"" + query + "\"}")
                .build();
    }

    @Test
    void 预算内正常执行() {
        AtomicInteger calls = new AtomicInteger();
        SearchBudgetGuard guard = new SearchBudgetGuard(
                (req, mem) -> {
                    calls.incrementAndGet();
                    return "ok";
                }, 3);
        String r = guard.execute(searchReq("q1"), "session-1");
        assertEquals("ok", r);
        assertEquals(1, calls.get());
    }

    @Test
    void 超预算返回降级提示不执行真实工具() {
        AtomicInteger calls = new AtomicInteger();
        SearchBudgetGuard guard = new SearchBudgetGuard(
                (req, mem) -> {
                    calls.incrementAndGet();
                    return "ok";
                }, 2);
        guard.execute(searchReq("q1"), "s1");
        guard.execute(searchReq("q2"), "s1");
        String blocked = guard.execute(searchReq("q3"), "s1");
        assertTrue(blocked.contains("上限"));
        assertEquals(2, calls.get(), "预算外不得再执行真实搜索");
    }

    @Test
    void 非搜索工具不受预算限制() {
        AtomicInteger calls = new AtomicInteger();
        SearchBudgetGuard guard = new SearchBudgetGuard(
                (req, mem) -> {
                    calls.incrementAndGet();
                    return "tool-ok";
                }, 0);
        ToolExecutionRequest memReq = ToolExecutionRequest.builder()
                .name("recallSharedMemory")
                .arguments("{}")
                .build();
        assertEquals("tool-ok", guard.execute(memReq, "s1"));
        assertEquals(1, calls.get());
    }

    @Test
    void 会话隔离与清理() {
        SearchBudgetGuard guard = new SearchBudgetGuard((req, mem) -> "ok", 1);
        guard.execute(searchReq("q"), "a");
        guard.execute(searchReq("q"), "b");
        guard.clearSession("a");
        // a 清理后可再次搜索，b 不受影响
        assertEquals("ok", guard.execute(searchReq("q2"), "a"));
    }
}
