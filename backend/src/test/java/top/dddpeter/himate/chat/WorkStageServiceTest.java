package top.dddpeter.himate.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.config.AgentTuningSettings;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.db.TodoStore;

import java.nio.file.Path;
import java.util.List;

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
        assertTrue(guidance.contains("spawnReadonlyAgent"), "委派指引点名子代理工具");
        assertTrue(guidance.contains("复核 diff"), "集成方要复核 diff 并跑测试");
        assertTrue(guidance.contains(WorkStageService.BLOCKED_MARK), "受阻出口写进执行阶段指引");
        assertFalse(guidance.contains("并行"), "子代理调用顺序执行，指引不承诺并行");
        assertTrue(WorkStageService.keepPlanning("哪个方案？"));
        assertTrue(WorkStageService.keepPlanning("A or B?"));
        assertFalse(WorkStageService.keepPlanning("好的。"));
    }

    // ==================== 完成闸门（PLAN-AUTO-PLAN-EXECUTE T4） ====================

    private static TodoStore.TodoItem item(String content, String status) {
        return new TodoStore.TodoItem(content, status, null);
    }

    private WorkStageService inExecute() {
        WorkStageService service = newService();
        service.enterExecute("s1", "D:/proj/docs/plans/PLAN-x.md");
        return service;
    }

    @Test
    void 执行阶段清单未完成则续跑并累计段数() {
        WorkStageService service = inExecute();
        WorkStageService.GateDecision decision = service.evaluateGate("s1",
                List.of(item("抽取登录逻辑", "completed"), item("补单元测试", "in_progress"),
                        item("更新文档", "pending")),
                true, 5);
        assertTrue(decision.proceed());
        assertEquals(2, decision.unfinished());
        assertTrue(decision.message().startsWith("继续当前任务"), decision.message());
        assertTrue(decision.message().contains("（进行中）补单元测试"));
        assertTrue(decision.message().contains("更新文档"));
        assertFalse(decision.message().contains("抽取登录逻辑"), "已完成项不进续跑消息");
        assertEquals(1, service.stageOf("s1").gateCount());
        // 新实例（模拟重启）段数仍在
        assertEquals(1, new WorkStageService(store, modes, tuning, new ObjectMapper())
                .stageOf("s1").gateCount());
    }

    @Test
    void 清单全部完成则任务链收口回auto() {
        WorkStageService service = inExecute();
        assertTrue(service.evaluateGate("s1", List.of(item("抽取登录逻辑", "completed")), true, 5).idle());
        assertEquals(WorkStageService.AUTO, service.stageOf("s1").stage());
    }

    @Test
    void 清单连续两段无进展即停手() {
        WorkStageService service = inExecute();
        List<TodoStore.TodoItem> same = List.of(item("抽取登录逻辑", "pending"), item("补单元测试", "pending"));
        assertTrue(service.evaluateGate("s1", same, true, 5).proceed());
        WorkStageService.GateDecision second = service.evaluateGate("s1", same, true, 5);
        assertFalse(second.proceed());
        assertEquals(2, second.unfinished());
        assertTrue(second.blockReason().contains("无进展"));
        assertEquals(WorkStageService.EXECUTE, service.stageOf("s1").stage(), "停手不丢阶段：用户发「继续」仍按执行计划走");
        // 有进展（状态变了）才再续
        List<TodoStore.TodoItem> progressed = List.of(item("抽取登录逻辑", "completed"), item("补单元测试", "pending"));
        assertTrue(service.evaluateGate("s1", progressed, true, 5).proceed());
        assertEquals(2, service.stageOf("s1").gateCount());
    }

    @Test
    void 续跑段数达上限即停手() {
        WorkStageService service = inExecute();
        for (int i = 1; i <= 5; i++) {
            assertTrue(service.evaluateGate("s1", List.of(item("第 " + i + " 步", "pending")), true, 5).proceed(),
                    "第 " + i + " 段应续跑");
        }
        WorkStageService.GateDecision sixth =
                service.evaluateGate("s1", List.of(item("第 6 步", "pending")), true, 5);
        assertFalse(sixth.proceed());
        assertTrue(sixth.blockReason().contains("上限"));
        assertEquals(5, service.stageOf("s1").gateCount());
    }

    @Test
    void 受阻标记条目不计入未完成() {
        WorkStageService service = inExecute();
        assertTrue(service.evaluateGate("s1", List.of(
                item("[受阻] 第三方接口没有测试环境，需要用户决定是否 mock", "pending"),
                item("【受阻】等用户给素材", "in_progress"),
                item("抽取登录逻辑", "completed")), true, 5).idle());
        assertEquals(WorkStageService.AUTO, service.stageOf("s1").stage());
    }

    @Test
    void 闸门可关闭且上限为零只提示不续跑() {
        WorkStageService off = inExecute();
        assertTrue(off.evaluateGate("s1", List.of(item("补单元测试", "pending")), false, 5).idle());
        assertEquals(WorkStageService.EXECUTE, off.stageOf("s1").stage(), "关闭闸门时不动阶段");

        WorkStageService zero = inExecute();
        WorkStageService.GateDecision decision =
                zero.evaluateGate("s1", List.of(item("补单元测试", "pending")), true, 0);
        assertFalse(decision.proceed());
        assertTrue(decision.blockReason().contains("设为 0"));
        assertEquals(0, zero.stageOf("s1").gateCount());
    }

    @Test
    void 非执行阶段闸门不适用() {
        WorkStageService service = newService();
        service.beginTurn("s1", COMPLEX, false);
        assertTrue(service.evaluateGate("s1", List.of(item("补单元测试", "pending")), true, 5).idle());
        assertEquals(WorkStageService.PLAN, service.stageOf("s1").stage());
        assertTrue(service.evaluateGate("s2", List.of(item("补单元测试", "pending")), true, 5).idle());
        assertTrue(service.evaluateGate(null, null, true, 5).idle());
    }

    @Test
    void 续跑消息只列前三条并截断长条目() {
        String longContent = "很".repeat(80);
        String message = WorkStageService.gateMessage(4, List.of(
                item("第一步", "pending"), item(longContent, "pending"), item("第三步", "pending"),
                item("第四步", "pending")));
        assertTrue(message.contains("还有 4 项未完成"));
        assertTrue(message.contains(" 等"), "没列全的条数以「等」收尾");
        assertFalse(message.contains("第四步"), "只列前三条");
        assertFalse(message.contains("很".repeat(61)), "超过 60 字的条目截断");
        assertTrue(message.contains("很".repeat(60) + "…"));
        assertTrue(message.endsWith(WorkStageService.BLOCKED_EXIT), "受阻出口写进续跑消息");
    }
}
