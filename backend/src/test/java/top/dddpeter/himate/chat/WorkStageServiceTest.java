package top.dddpeter.himate.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.config.AgentTuningSettings;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.SessionMetaStore;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 回合级工作阶段（PLAN-AUTO-PLAN-EXECUTE T1）：规则进规划、续跑继承、跨回合保持、
 * 跳过与放弃回到自由执行、持久化，以及阶段指引与写门文案。
 */
class WorkStageServiceTest {

    private static final String COMPLEX = "帮我做个计划：重构登录模块";
    private static final String TRIVIAL = "今天天气怎么样";

    @TempDir
    Path tempDir;

    private JdbcTemplate jdbc;
    private SessionMetaStore store;
    private ChatModeService modes;
    private AgentTuningSettings tuning;

    private WorkStageService newService() {
        return newService(true);
    }

    private WorkStageService newService(boolean autoPlanFirst) {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        store = new SessionMetaStore(jdbc);
        if (!autoPlanFirst) {
            store.putConfig(AgentTuningSettings.KEY_PLAN_AUTO_PLAN_FIRST, "false");
        }
        tuning = new AgentTuningSettings(store, 0.5, 0.2, 0.2, 0.0, 8, 200, 300, true);
        modes = new ChatModeService(store);
        return new WorkStageService(store, modes, tuning, new ObjectMapper());
    }

    @Test
    void 默认auto且自由执行下只给轻引导() {
        WorkStageService service = newService();
        assertEquals(WorkStageService.AUTO, service.stageOf("s1").stage());
        assertNull(service.planDenial("s1", "写文件"));
        assertEquals(WorkStageService.AUTO_HINT, service.promptSection("s1", true));
        assertEquals("", service.promptSection("s1", false), "只读档下不叠加阶段提示");
        assertEquals(WorkStageService.AUTO, service.stageOf(null).stage());
    }

    @Test
    void 复杂任务进规划阶段并持久化() {
        WorkStageService service = newService();
        WorkStageService.Stage stage = service.beginTurn("s1", COMPLEX, false);
        assertEquals(WorkStageService.PLAN, stage.stage());
        String denial = service.planDenial("s1", "写文件");
        assertNotNull(denial);
        assertTrue(denial.contains("submitPlan"));
        assertTrue(denial.contains("写文件"));
        assertEquals(WorkStageService.PLAN_GUIDANCE, service.promptSection("s1", true));

        // 新实例（模拟重启）从库里恢复
        WorkStageService.Stage restored = new WorkStageService(store, modes, tuning, new ObjectMapper())
                .stageOf("s1");
        assertEquals(WorkStageService.PLAN, restored.stage());
    }

    @Test
    void 琐碎消息保持auto() {
        WorkStageService service = newService();
        assertEquals(WorkStageService.AUTO, service.beginTurn("s1", TRIVIAL, false).stage());
        assertNull(service.planDenial("s1", "写文件"));
    }

    @Test
    void 续跑段继承执行阶段与新任务重置() {
        WorkStageService service = newService();
        service.enterExecute("s1", "D:/proj/docs/plans/PLAN-x.md");
        assertEquals(service.stageOf("s1"), service.beginTurn("s1", "继续当前任务：重构登录模块", true));
        assertEquals("D:/proj/docs/plans/PLAN-x.md", service.stageOf("s1").planPath());
        assertTrue(service.promptSection("s1", true).contains("PLAN-x.md"));

        assertEquals(WorkStageService.AUTO, service.beginTurn("s1", "再帮我看另一个问题", false).stage());
    }

    @Test
    void 规划阶段跨回合保持直到计划获批或明说跳过() {
        WorkStageService service = newService();
        service.beginTurn("s1", COMPLEX, false);
        assertEquals(WorkStageService.PLAN, service.beginTurn("s1", "用方案 A", false).stage(),
                "回答规划者的提问不应被当成新任务");
        assertEquals(WorkStageService.AUTO, service.beginTurn("s1", "直接做，不用规划", false).stage());

        service.beginTurn("s1", COMPLEX, false);
        service.enterExecute("s1", null);
        assertEquals(WorkStageService.EXECUTE, service.stageOf("s1").stage());
    }

    @Test
    void 开关关闭时不进规划() {
        WorkStageService service = newService(false);
        assertEquals(WorkStageService.AUTO, service.beginTurn("s1", COMPLEX, false).stage());
    }

    @Test
    void 用户选只读档时不插手() {
        WorkStageService service = newService();
        modes.setMode("s1", ChatModeService.PLAN);
        assertEquals(WorkStageService.AUTO, service.beginTurn("s1", COMPLEX, false).stage());
        assertEquals("", service.promptSection("s1", false));
    }

    @Test
    void 规划回合在提问则保持否则视为放弃() {
        WorkStageService service = newService();
        service.beginTurn("s1", COMPLEX, false);
        service.settlePlanTurn("s1", "先确认一下：要保留旧接口吗？");
        assertEquals(WorkStageService.PLAN, service.stageOf("s1").stage());

        service.settlePlanTurn("s1", "我觉得这个任务不需要改。");
        assertEquals(WorkStageService.AUTO, service.stageOf("s1").stage());

        service.enterExecute("s1", null);
        service.settlePlanTurn("s1", "没有问号的收尾");
        assertEquals(WorkStageService.EXECUTE, service.stageOf("s1").stage(), "执行阶段不受规划收口影响");
    }

    @Test
    void 执行阶段指引在无存档路径时也可读() {
        String guidance = WorkStageService.executeGuidance(null);
        assertFalse(guidance.isEmpty());
        assertTrue(guidance.contains("in_progress"));
        assertTrue(WorkStageService.keepPlanning("哪个方案？"));
        assertTrue(WorkStageService.keepPlanning("A or B?"));
        assertFalse(WorkStageService.keepPlanning("好的。"));
    }
}
