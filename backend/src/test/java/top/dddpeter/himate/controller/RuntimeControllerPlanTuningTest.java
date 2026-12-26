package top.dddpeter.himate.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.config.AgentTuningSettings;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.logging.LogbackRelocator;
import top.dddpeter.himate.logging.LogDirSettings;
import top.dddpeter.himate.runtime.RuntimeInfoService;
import top.dddpeter.himate.service.AssistantRegistry;
import top.dddpeter.himate.service.ModelProfileCatalog;
import top.dddpeter.himate.tools.StorageMigrationService;
import top.dddpeter.himate.tools.StoragePathService;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Agent 参数接口里的「自动规划执行」部分（PLAN-AUTO-PLAN-EXECUTE）：保存后读得回、
 * 越界不落库、清空回默认、未知键拒绝。
 */
class RuntimeControllerPlanTuningTest {

    @TempDir
    Path tempDir;

    private SessionMetaStore store;
    private AgentTuningSettings tuning;
    private RuntimeController controller;

    private RuntimeController newController() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        store = new SessionMetaStore(jdbc);
        tuning = new AgentTuningSettings(store, 0.5, 0.2, 0.2, 0.0, 8, 200, 300, true);
        return new RuntimeController(mock(RuntimeInfoService.class), mock(LogDirSettings.class),
                mock(LogbackRelocator.class), tuning, mock(AssistantRegistry.class),
                mock(ModelProfileCatalog.class), mock(StoragePathService.class),
                mock(StorageMigrationService.class));
    }

    private static Map<String, Object> body(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    @Test
    void 默认值随接口下发且标注为默认() {
        controller = newController();
        Map<String, Object> m = controller.agentTuning();
        assertEquals(true, m.get("planAutoFirst"));
        assertEquals("default", m.get("planAutoFirstSource"));
        assertEquals(false, m.get("planRequireApproval"));
        assertEquals(true, m.get("planCompletionGate"));
        assertEquals(5, m.get("planGateMaxContinuations"));
        assertEquals(4, m.get("todoMaxInProgress"));
        assertEquals(4, m.get("llmTransientRetries"));
        assertEquals(30_000L, m.get("llmBackoffMaxMs"));
        assertEquals("default", m.get("llmBackoffMaxMsSource"));
    }

    @Test
    void 保存后读得回并标注为已自定义() {
        controller = newController();
        Map<String, Object> saved = controller.putAgentTuning(body(
                "planAutoFirst", false,
                "planRequireApproval", true,
                "planGateMaxContinuations", 3,
                "llmBackoffMaxMs", 5000));

        assertNull(saved.get("error"), () -> "保存失败：" + saved.get("error"));
        assertEquals(false, saved.get("planAutoFirst"));
        assertEquals("db", saved.get("planAutoFirstSource"));
        assertEquals(true, saved.get("planRequireApproval"));
        assertEquals(3, saved.get("planGateMaxContinuations"));
        assertEquals(5_000L, saved.get("llmBackoffMaxMs"));
        assertEquals("db", saved.get("llmBackoffMaxMsSource"));
        // 内存值同步更新（运行中的逻辑立刻读到新值）
        assertFalse(tuning.planAutoFirstEnabled());
        assertTrue(tuning.planRequireApproval());
        assertEquals(3, tuning.planGateMaxContinuations());
        assertEquals(5_000L, tuning.llmBackoffMaxMs());
    }

    @Test
    void 越界时不落库不留半截状态() {
        controller = newController();
        Map<String, Object> rejected = controller.putAgentTuning(body(
                "planAutoFirst", false,
                "planGateMaxContinuations", 99));

        assertEquals(false, rejected.get("ok"));
        assertTrue(String.valueOf(rejected.get("error")).contains("agent.plan.gate-max-continuations"),
                () -> "错误应指明是哪一项：" + rejected.get("error"));
        // 同一批里合法的那一项也不能落下
        assertTrue(tuning.planAutoFirstEnabled());
        assertFalse(tuning.dbSet(AgentTuningSettings.KEY_PLAN_AUTO_PLAN_FIRST));
    }

    @Test
    void 整数项传空即清除自定义回到默认() {
        controller = newController();
        controller.putAgentTuning(body("todoMaxInProgress", 2));
        assertEquals(2, tuning.todoMaxInProgress());

        Map<String, Object> cleared = controller.putAgentTuning(body("todoMaxInProgress", ""));

        assertNull(cleared.get("error"), () -> "清除失败：" + cleared.get("error"));
        assertEquals(4, cleared.get("todoMaxInProgress"));
        assertEquals("default", cleared.get("todoMaxInProgressSource"));
        assertEquals(4, tuning.todoMaxInProgress());
    }

    @Test
    void 不传的字段保持不变() {
        controller = newController();
        controller.putAgentTuning(body("llmTransientRetries", 0));
        Map<String, Object> after = controller.putAgentTuning(body("planAutoFirst", false));

        assertEquals(0, after.get("llmTransientRetries"), "未传的项不被重置");
        assertEquals(false, after.get("planAutoFirst"));
    }
}
