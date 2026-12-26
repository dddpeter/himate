package top.dddpeter.himate.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.config.AgentTuningSettings;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.db.TodoStore;
import top.dddpeter.himate.tools.ShellConfirmService;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 计划出口工具（PLAN-AUTO-PLAN-EXECUTE T2/T3）：校验、执行清单落库、存档、审批。
 */
class PlanSubmitToolsTest {

    private static final String PLAN = """
            # 登录模块重构计划

            目标：把登录逻辑抽到独立服务，验收标准是现有用例全过。

            ## 改动
            - service/LoginService.java 抽出 validate 方法

            ## 执行清单
            - [ ] 抽取登录逻辑
            - [ ] 补单元测试
            - [x] 已完成的调研
            """;

    @TempDir
    Path tempDir;

    private JdbcTemplate jdbc;
    private TodoStore todoStore;
    private PlanArchiveService planArchive;
    private WorkStageService workStages;
    private SessionMetaStore store;
    private ChatModeService modes;

    private AgentTuningSettings newTuning() {
        return new AgentTuningSettings(store, 0.5, 0.2, 0.2, 0.0, 8, 200, 300, true);
    }

    private PlanSubmitTools newTools(boolean requireApproval, ShellConfirmService confirmService) {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        store = new SessionMetaStore(jdbc);
        if (requireApproval) {
            store.putConfig(AgentTuningSettings.KEY_PLAN_REQUIRE_APPROVAL, "true");
        }
        todoStore = new TodoStore(jdbc, new DataSourceTransactionManager(ds));
        planArchive = mock(PlanArchiveService.class);
        modes = new ChatModeService(store);
        workStages = new WorkStageService(store, modes, newTuning(), new ObjectMapper());
        return new PlanSubmitTools(todoStore, planArchive, workStages, newTuning(), confirmService);
    }

    @Test
    void 校验失败给出具体原因() {
        assertEquals("计划为空", PlanSubmitTools.validate(""));
        assertTrue(PlanSubmitTools.validate("没有标题的计划\n- [ ] 做点事").startsWith("计划必须以 # 标题开头"));
        assertEquals("计划过短（不足 " + PlanSubmitTools.MIN_SUBMIT_CHARS + " 字）",
                PlanSubmitTools.validate("# 小计划\n- [ ] 做点事"));
        String noChecklist = "# 标题\n" + "这是一段足够长的计划正文，但没有执行清单。".repeat(4);
        assertTrue(PlanSubmitTools.validate(noChecklist).startsWith("缺少执行清单"));
        assertNull(PlanSubmitTools.validate(PLAN.strip()));
    }

    @Test
    void 提交后进入执行阶段并把执行清单落成任务清单() {
        PlanSubmitTools tools = newTools(false, null);
        workStages.beginTurn("s1", "帮我做个计划：重构登录模块", false);

        String result = tools.submitPlan(PLAN, "s1");

        assertTrue(result.contains("计划已批准并进入执行阶段"), result);
        assertTrue(result.contains("执行清单已建立（2 项）"), result);
        assertEquals(WorkStageService.EXECUTE, workStages.stageOf("s1").stage());
        List<TodoStore.TodoItem> current = todoStore.findBatches("s1").get(0).items();
        assertEquals(2, current.size(), "[x] 已完成项不进清单");
        assertEquals("抽取登录逻辑", current.get(0).content());
        assertEquals("pending", current.get(0).status());
        assertEquals("补单元测试", current.get(1).content());
        // 简短计划不落 docs/plans
        verify(planArchive, never()).archive(anyString(), anyString());
    }

    @Test
    void 长计划存档并记录路径() {
        PlanSubmitTools tools = newTools(false, null);
        String body = "# 大计划\n\n" + "这是计划正文的一行说明，用来把篇幅撑过存档门槛。\n".repeat(8)
                + "\n## 执行清单\n- [ ] 第一步\n- [ ] 第二步\n";
        when(planArchive.archive(eq("s1"), anyString())).thenReturn("D:/proj/docs/plans/PLAN-x.md");

        tools.submitPlan(body, "s1");

        verify(planArchive).archive(eq("s1"), anyString());
        assertEquals("D:/proj/docs/plans/PLAN-x.md", workStages.stageOf("s1").planPath());
    }

    @Test
    void 未通过校验不改变阶段() {
        PlanSubmitTools tools = newTools(false, null);
        workStages.beginTurn("s1", "帮我做个计划：重构登录模块", false);

        String result = tools.submitPlan("没有标题的计划", "s1");

        assertTrue(result.contains("计划未通过校验"), result);
        assertEquals(WorkStageService.PLAN, workStages.stageOf("s1").stage());
        assertTrue(todoStore.findBatches("s1").isEmpty());
    }

    @Test
    void 无会话上下文拒绝提交() {
        assertTrue(newTools(false, null).submitPlan(PLAN, null).contains("缺少会话上下文"));
    }

    @Test
    void 勾选清单解析跳过已完成并截断超长() {
        List<String> items = PlanSubmitTools.checklistOf(
                "# t\n- [ ]  前后空白  \n* [x] 已完成\n+ [ ] 第二项\n- [] 空内容\n- [ ] " + "长".repeat(1200));
        assertEquals(3, items.size());
        assertEquals("前后空白", items.get(0));
        assertEquals("第二项", items.get(1));
        assertEquals(1000, items.get(2).length());
        assertEquals("t", PlanSubmitTools.titleOf("# t\n正文"));
        assertEquals("标题", PlanSubmitTools.titleOf("##  标题 \n正文"));
    }

    @Test
    void 审批被拒不进入执行阶段() {
        ShellConfirmService confirmService = new ShellConfirmService(null);
        PlanSubmitTools tools = newTools(true, confirmService);
        tools.setConfirmNotifier("s1", (confirmId, description, kind) -> {
            assertEquals("plan", kind);
            assertTrue(description.contains("登录模块重构计划"));
            confirmService.settle(confirmId, false);
        });
        workStages.beginTurn("s1", "帮我做个计划：重构登录模块", false);

        String result = tools.submitPlan(PLAN, "s1");

        assertTrue(result.contains("计划未获用户批准"), result);
        assertEquals(WorkStageService.PLAN, workStages.stageOf("s1").stage());
        assertTrue(todoStore.findBatches("s1").isEmpty());
    }

    @Test
    void 审批通过后进入执行阶段() {
        ShellConfirmService confirmService = new ShellConfirmService(null);
        PlanSubmitTools tools = newTools(true, confirmService);
        tools.setConfirmNotifier("s1", (confirmId, description, kind) -> confirmService.settle(confirmId, true));

        String result = tools.submitPlan(PLAN, "s1");

        assertTrue(result.contains("计划已批准并进入执行阶段"), result);
        assertEquals(WorkStageService.EXECUTE, workStages.stageOf("s1").stage());
    }
}
