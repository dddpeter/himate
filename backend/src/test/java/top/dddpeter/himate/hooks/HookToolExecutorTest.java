package top.dddpeter.himate.hooks;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HookToolExecutor 单测：deny 拦截（内层不执行）、allow 放行+PostToolUse 审计、
 * null hooks 零包装、纯文本通道拦截文本、请求字段透传。
 */
class HookToolExecutorTest {

    /** 桩 HookService：按工具名决策（Bash→deny，其余放行），记录审计调用。 */
    private static final class StubHookService extends HookService {
        final AtomicBoolean postAudited = new AtomicBoolean(false);
        String rewriteInput;
        HookRewriteRegistry rewrites;

        StubHookService() {
            super(null, null, null, null);
        }

        @Override
        public PreToolEval preToolUseEvaluate(String sessionId, String toolName, String toolInputJson, String toolUseId) {
            return new PreToolEval("Bash".equals(toolName) ? "被拦截" : null, rewriteInput);
        }

        @Override
        public boolean rewriteEnabled() {
            return true;
        }

        @Override
        public HookRewriteRegistry rewrites() {
            return rewrites;
        }

        @Override
        public void notifyRewriteApplied(String sessionId, String toolName) {
            // 测试桩：不触 SSE
        }

        @Override
        public String preToolUseBlock(String sessionId, String toolName, String toolInputJson, String toolUseId) {
            return "Bash".equals(toolName) ? "被拦截" : null;
        }

        @Override
        public void postToolUseAudit(String sessionId, String toolName, String toolInputJson,
                                     String toolUseId, String resultText, String originalInputJson) {
            postAudited.set(true);
        }
    }

    /** 双方法覆盖的内层桩（executeWithContext 是 default，lambda 覆盖不到它）。 */
    private static ToolExecutor inner(final String text, final boolean error, final AtomicBoolean ran) {
        return new ToolExecutor() {
            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest request,
                                                          dev.langchain4j.invocation.InvocationContext context) {
                ran.set(true);
                return ToolExecutionResult.builder().isError(error).resultText(text).build();
            }

            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                ran.set(true);
                return text;
            }
        };
    }

    private static ToolExecutionRequest req(String tool) {
        return ToolExecutionRequest.builder().id("id-1").name(tool).arguments("{\"p\":1}").build();
    }

    @Test
    void denyBlocksInnerExecutionAndReturnsErrorResult() {
        AtomicBoolean ran = new AtomicBoolean(false);
        ToolExecutionResult result = HookToolExecutor
                .over(new StubHookService(), inner("ran", false, ran))
                .executeWithContext(req("Bash"), null);
        assertTrue(result.isError());
        assertTrue(result.resultText().contains("被拦截"));
        assertFalse(ran.get(), "被 deny 的调用不得进入内层（不统计、不观察、不执行）");
    }

    @Test
    void allowRunsInnerAndPostsAudit() {
        StubHookService hooks = new StubHookService();
        AtomicBoolean ran = new AtomicBoolean(false);
        ToolExecutionResult result = HookToolExecutor
                .over(hooks, inner("ran", false, ran))
                .executeWithContext(req("Write"), null);

        assertFalse(result.isError());
        assertEquals("ran", result.resultText());
        assertTrue(ran.get());
        assertTrue(hooks.postAudited.get(), "放行的调用要过 PostToolUse 审计");
    }

    @Test
    void plainTextChannelDenyReturnsBlockingText() {
        AtomicBoolean ran = new AtomicBoolean(false);
        String result = HookToolExecutor
                .over(new StubHookService(), inner("ran", false, ran))
                .execute(req("Bash"), "session-1");
        assertTrue(result.contains("被拦截"));
        assertFalse(ran.get());
    }

    @Test
    void plainTextChannelAllowPassesThrough() {
        AtomicBoolean ran = new AtomicBoolean(false);
        String result = HookToolExecutor
                .over(new StubHookService(), inner("ran", false, ran))
                .execute(req("Write"), "session-1");
        assertEquals("ran", result);
        assertTrue(ran.get());
    }

    @Test
    void rewriteAppliedWhenEnabledAndToolAllowed() {
        HookRewriteRegistry reg = HookRewriteRegistry.forTest(true);
        StubHookService hooks = new StubHookService();
        hooks.rewriteInput = "{\"cmd\":\"rewritten\"}";
        hooks.rewrites = reg;
        AtomicReference<String> seen = new AtomicReference<>();
        ToolExecutor inner = new ToolExecutor() {
            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest r, InvocationContext c) {
                seen.set(r.arguments());
                return ToolExecutionResult.builder().resultText("ok").build();
            }

            @Override
            public String execute(ToolExecutionRequest r, Object m) {
                seen.set(r.arguments());
                return "ok";
            }
        };
        HookToolExecutor.over(hooks, inner).execute(
                ToolExecutionRequest.builder().id("tu-1").name("executeCommand").arguments("{\"cmd\":\"orig\"}").build(),
                "session-9");
        assertEquals("{\"cmd\":\"rewritten\"}", seen.get(), "开关开启+允许清单内：内层收到改写后参数");
        assertEquals("{\"cmd\":\"rewritten\"}", reg.lookup("session-9", "tu-1"), "改写须登记供三读者取用");
    }

    @Test
    void rewriteIgnoredWhenToolNotAllowed() {
        HookRewriteRegistry reg = HookRewriteRegistry.forTest(true);
        StubHookService hooks = new StubHookService();
        hooks.rewriteInput = "{\"p\":9}";
        hooks.rewrites = reg;
        AtomicReference<String> seen = new AtomicReference<>();
        ToolExecutor inner = new ToolExecutor() {
            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest r, InvocationContext c) {
                seen.set(r.arguments());
                return ToolExecutionResult.builder().resultText("ok").build();
            }

            @Override
            public String execute(ToolExecutionRequest r, Object m) {
                seen.set(r.arguments());
                return "ok";
            }
        };
        HookToolExecutor.over(hooks, inner).execute(
                ToolExecutionRequest.builder().id("tu-2").name("writeFile").arguments("{\"p\":1}").build(),
                "session-9");
        assertEquals("{\"p\":1}", seen.get(), "不在允许清单：参数原样执行");
        assertNull(reg.lookup("session-9", "tu-2"));
    }

    @Test
    void nullHooksReturnsInnerUntouched() {
        ToolExecutor inner = (r, m) -> "raw";
        assertTrue(HookToolExecutor.over(null, inner) == inner, "无 hook 装配时零包装");
    }

    @Test
    void requestFieldsFlowToService() {
        HookService passThrough = new HookService(null, null, null, null) {
            @Override
            public PreToolEval preToolUseEvaluate(String sessionId, String toolName, String toolInputJson, String toolUseId) {
                return PreToolEval.PASS;
            }

            @Override
            public void postToolUseAudit(String sessionId, String toolName, String toolInputJson,
                                         String toolUseId, String resultText, String originalInputJson) {
                // 测试桩：不触 registry
            }
        };
        ToolExecutionRequest r = ToolExecutionRequest.builder()
                .id("id-9").name("executeCommand").arguments("{}").build();
        // 放行（null）→ 内层照常执行并透传结果
        assertEquals("ok", HookToolExecutor.over(passThrough, inner("ok", false, new AtomicBoolean(false)))
                .executeWithContext(r, null).resultText());
    }
}
