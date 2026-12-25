package top.dddpeter.himate.config;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 子代理派生类工具的超时覆盖（PLAN-WRITABLE-SUBAGENT 实机验证）。
 *
 * <p>实机验证踩出的坑：全局工具超时默认 120s，可写子代理内部预算 500s——
 * 外层 ToolTimeoutExecutor 先把 Task 调用掐断，内层预算形同虚设，
 * 表现为「派子代理必超时」。修法是按工具名给外层更长的预算。
 */
class McpFirstToolProviderTimeoutTest {

    @Test
    void 无覆盖时用全局超时() {
        McpFirstToolProvider provider = new McpFirstToolProvider(null, java.util.List.of(),
                java.util.Set.of(), null, null, null, 120_000L);
        assertEquals(120_000L, provider.timeoutFor("Task"));
        assertEquals(120_000L, provider.timeoutFor("writeFile"));
    }

    @Test
    void 覆盖生效时按工具名取更长预算() {
        McpFirstToolProvider provider = new McpFirstToolProvider(null, java.util.List.of(),
                java.util.Set.of(), null, null, null, 120_000L,
                Map.of("Task", 560_000L, "spawnWritableAgent", 560_000L));
        assertEquals(560_000L, provider.timeoutFor("Task"));
        assertEquals(560_000L, provider.timeoutFor("spawnWritableAgent"));
        // 未覆盖的工具仍走全局值
        assertEquals(120_000L, provider.timeoutFor("writeFile"));
    }

    @Test
    void 覆盖值不大于全局值时按全局处理() {
        // 覆盖的本意是「给更长时间」；传更小的值是配置错误，不静默把工具掐得更短
        McpFirstToolProvider provider = new McpFirstToolProvider(null, java.util.List.of(),
                java.util.Set.of(), null, null, null, 120_000L,
                Map.of("Task", 60_000L));
        assertEquals(120_000L, provider.timeoutFor("Task"));
    }

    @Test
    void 非正覆盖值被忽略() {
        McpFirstToolProvider provider = new McpFirstToolProvider(null, java.util.List.of(),
                java.util.Set.of(), null, null, null, 120_000L,
                Map.of("Task", 0L));
        assertEquals(120_000L, provider.timeoutFor("Task"));
    }

    @Test
    void 子代理工具预算高于全局工具超时() {
        AgentTuningSettings settings = new AgentTuningSettings(
                org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class),
                0.5, 0.2, 0.2, 0.0, 8, 200, 300, true);
        Map<String, Long> overrides = settings.subagentToolTimeoutOverrides();
        long global = settings.toolTimeoutMsOrDefault();
        assertTrue(overrides.get("Task") > global,
                "Task 的外层预算必须大于全局工具超时，否则内层 500s 预算用不到");
        assertTrue(overrides.get("spawnWritableAgent") > global, "可写档外层预算必须大于全局工具超时");
        assertTrue(overrides.get("spawnReadonlyAgent") > global, "只读档外层预算必须大于全局工具超时");
    }
}
