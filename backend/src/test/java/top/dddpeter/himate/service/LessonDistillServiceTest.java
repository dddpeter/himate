package top.dddpeter.himate.service;

import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.config.AiConfig;
import top.dddpeter.himate.config.ModelFactory;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.LessonObservationStore;
import top.dddpeter.himate.db.LessonPendingStore;
import top.dddpeter.himate.model.ModelProfile;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 教训蒸馏层单测（PLAN-LESSON-PIPELINE 阶段 2）：四闸触发判定、防御式解析
 * （钳制/白名单/剥围栏）、短调用失败静默、候选落 pending 表全链路。
 */
class LessonDistillServiceTest {

    @TempDir
    Path tempDir;

    // ==================== 设施（建库范式同 LessonObservationRecorderTest） ====================

    private JdbcTemplate newJdbc() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve(UUID.randomUUID() + ".db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return jdbc;
    }

    /** ModelFactory mock：chatModelOf 返回固定回复的 mock ChatModel（短调用路径）。 */
    private ModelFactory mockFactory(String reply) {
        ModelFactory factory = Mockito.mock(ModelFactory.class);
        ChatModel model = Mockito.mock(ChatModel.class);
        Mockito.when(factory.chatModelOf(Mockito.any(), Mockito.any())).thenReturn(model);
        Mockito.when(model.chat(Mockito.anyString())).thenReturn(reply);
        return factory;
    }

    private static List<Map<String, Object>> newObservations(Long... ids) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Long id : ids) {
            Map<String, Object> m = new HashMap<>();
            m.put("id", id);
            out.add(m);
        }
        return out;
    }

    // ==================== 触发判定 ====================

    @Test
    void 触发判定_观察不足或无强信号或有积压不蒸() {
        var jdbc = newJdbc();
        var obs = new LessonObservationStore(jdbc);
        var pending = new LessonPendingStore(jdbc);
        LessonDistillService svc = new LessonDistillService(
                Mockito.mock(AiConfig.class), Mockito.mock(ModelFactory.class), obs, pending);
        // 2 条观察：不足 3
        obs.record("s1", LessonObservationStore.KIND_TOOL_ERROR, "grep", "sig-1", "{}");
        obs.record("s1", LessonObservationStore.KIND_TOOL_ERROR, "grep", "sig-2", "{}");
        assertFalse(svc.shouldDistill("s1"), "观察不足 3 条不应触发蒸馏");
        // 第 3 条仍是纯 TOOL_ERROR：无强信号不蒸
        obs.record("s1", LessonObservationStore.KIND_TOOL_ERROR, "sed", "sig-3", "{}");
        assertFalse(svc.shouldDistill("s1"), "无用户纠正/测试信号不应触发蒸馏");
        // 强信号到位 → 触发
        obs.record("s1", LessonObservationStore.KIND_USER_CORRECTION, null, null, "{}");
        assertTrue(svc.shouldDistill("s1"), "≥3 观察且含强信号应触发");
        // 已有未处置候选 → 不叠新批（确认卡没处理完不蒸馏风暴）
        pending.insert("s1", null, "project", "一个足够长的标题", "正文", null, null);
        assertFalse(svc.shouldDistill("s1"), "存在 PENDING 候选时不应再蒸");
    }

    @Test
    void 强信号口径_用户纠正与测试信号算_工具报错不算() {
        assertTrue(LessonDistillService.isStrong(LessonObservationStore.KIND_USER_CORRECTION));
        assertTrue(LessonDistillService.isStrong(LessonObservationStore.KIND_TEST_SIGNAL));
        assertFalse(LessonDistillService.isStrong(LessonObservationStore.KIND_TOOL_ERROR),
                "纯工具报错可能是网络抖动，不构成蒸馏理由");
        assertFalse(LessonDistillService.isStrong(null));
    }

    // ==================== 防御式解析 ====================

    @Test
    void 解析_合法JSON产出候选并钳制越界字段() {
        List<Map<String, Object>> obs = newObservations(1L, 2L);
        String json = "["
                + "{\"scope\":\"project\",\"title\":\"" + "长".repeat(60)
                + "\",\"body\":\"b\",\"confidence\":2.5,\"sourceIds\":[1,99]},"
                + "{\"scope\":\"global\",\"title\":\"t2\",\"body\":\"b2\",\"confidence\":0.4,\"sourceIds\":[]}]";
        List<LessonDistillService.Candidate> out = LessonDistillService.parse(json, obs);
        assertEquals(2, out.size(), "两条合法候选都应产出");
        assertEquals(40, out.get(0).title().length(), "title 超长应钳到 40 字");
        assertEquals(1.0, out.get(0).confidence(), "confidence 越界应钳到 1.0");
        assertEquals(List.of(1L), out.get(0).sourceIds(), "不存在的观察 id 应被过滤");
        assertEquals("global", out.get(1).scope());
    }

    @Test
    void 解析_剥think块与代码围栏后仍可解析() {
        String inner = "[{\"scope\":\"project\",\"title\":\"t\",\"body\":\"b\",\"confidence\":0.8,\"sourceIds\":[]}]";
        List<LessonDistillService.Candidate> a =
                LessonDistillService.parse("<think>推理过程</think>" + inner, List.of());
        assertEquals(1, a.size(), "think 块应被剥除");
        List<LessonDistillService.Candidate> b =
                LessonDistillService.parse("```json\n" + inner + "\n```", List.of());
        assertEquals(1, b.size(), "代码围栏应被剥除");
    }

    @Test
    void 解析_垃圾或空输出返回空候选() {
        assertTrue(LessonDistillService.parse(null, List.of()).isEmpty());
        assertTrue(LessonDistillService.parse("[]", List.of()).isEmpty());
        assertTrue(LessonDistillService.parse("我认为没有值得沉淀的教训", List.of()).isEmpty());
        String bad = "[{\"scope\":\"team\",\"title\":\"t\",\"body\":\"b\",\"confidence\":0.9}]";
        assertTrue(LessonDistillService.parse(bad, List.of()).isEmpty(), "scope 白名单外应跳过该条");
    }

    @Test
    void 解析_候选数量钳制到三条() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < 5; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"scope\":\"project\",\"title\":\"t").append(i)
                    .append("\",\"body\":\"b\",\"confidence\":0.9}");
        }
        sb.append(']');
        assertEquals(3, LessonDistillService.parse(sb.toString(), List.of()).size(), "最多产出 3 条");
    }

    // ==================== 短调用与全链路 ====================

    @Test
    void 短调用失败静默返回空候选() {
        ModelFactory factory = Mockito.mock(ModelFactory.class);
        ChatModel model = Mockito.mock(ChatModel.class);
        Mockito.when(factory.chatModelOf(Mockito.any(), Mockito.any())).thenReturn(model);
        Mockito.when(model.chat(Mockito.anyString())).thenThrow(new RuntimeException("boom"));
        LessonDistillService svc = new LessonDistillService(Mockito.mock(AiConfig.class), factory,
                new LessonObservationStore(newJdbc()), new LessonPendingStore(newJdbc()));
        assertTrue(svc.distill(newObservations(1L), new ModelProfile()).isEmpty(), "调用异常应静默返空");
    }

    @Test
    void 收尾蒸馏全链路_候选落pending表() {
        var jdbc = newJdbc();
        var obs = new LessonObservationStore(jdbc);
        var pending = new LessonPendingStore(jdbc);
        // 3 条观察（含强信号）满足触发
        obs.record("s9", LessonObservationStore.KIND_TOOL_ERROR, "grep", "sig-1", "{\"errorHead\":\"boom\"}");
        obs.record("s9", LessonObservationStore.KIND_TOOL_ERROR, "grep", "sig-2", "{}");
        obs.record("s9", LessonObservationStore.KIND_USER_CORRECTION, null, null,
                "{\"messageHead\":\"别用 grep 读大文件\"}");
        AiConfig ai = Mockito.mock(AiConfig.class);
        Mockito.when(ai.defaultProfile()).thenReturn(new ModelProfile());
        String json = "[{\"scope\":\"project\",\"title\":\"grep 大文件先看行数\",\"body\":\"报错后先查路径\","
                + "\"confidence\":0.8,\"sourceIds\":[1,3]}]";
        LessonDistillService svc = new LessonDistillService(ai, mockFactory(json), obs, pending);
        assertEquals(1, svc.distillFor("s9", "turn-1"), "应产出 1 条候选");
        assertEquals(1, pending.countPending("s9"), "候选应落 pending 表待确认");
        Map<String, Object> row = pending.listBySession("s9").get(0);
        assertEquals("s9", row.get("session_id"));
        assertEquals("turn-1", row.get("turn_id"));
        assertEquals("grep 大文件先看行数", row.get("title"));
    }

    @Test
    void 收尾蒸馏_无默认档案或垃圾回复时零产出() {
        var jdbc = newJdbc();
        var obs = new LessonObservationStore(jdbc);
        var pending = new LessonPendingStore(jdbc);
        obs.record("s8", LessonObservationStore.KIND_USER_CORRECTION, null, null, "{}");
        obs.record("s8", LessonObservationStore.KIND_TOOL_ERROR, "grep", "sig", "{}");
        obs.record("s8", LessonObservationStore.KIND_TOOL_ERROR, "sed", "sig2", "{}");
        // 无默认档案：连模型都不该碰
        AiConfig empty = Mockito.mock(AiConfig.class);
        Mockito.when(empty.defaultProfile()).thenReturn(null);
        LessonDistillService a = new LessonDistillService(empty, Mockito.mock(ModelFactory.class), obs, pending);
        assertEquals(0, a.distillFor("s8", null), "无档案应零产出");
        // 模型回拒答话术：不可解析 → 零产出且不落候选
        AiConfig ai = Mockito.mock(AiConfig.class);
        Mockito.when(ai.defaultProfile()).thenReturn(new ModelProfile());
        LessonDistillService b = new LessonDistillService(ai, mockFactory("抱歉，我无法访问历史记录"), obs, pending);
        assertEquals(0, b.distillFor("s8", null), "不可解析回复应零产出");
        assertEquals(0, pending.countPending("s8"), "零产出不得落候选");
    }

    // ==================== 提示词 ====================

    @Test
    void 提示词携带观察行与输出契约() {
        Map<String, Object> row = new HashMap<>();
        row.put("id", 7L);
        row.put("kind", "USER_CORRECTION");
        row.put("payload_json", "{\"messageHead\":\"别用 tab 缩进\"}");
        String p = LessonDistillService.prompt(List.of(row));
        assertTrue(p.contains("#7"), "观察行号应进提示词");
        assertTrue(p.contains("别用 tab 缩进"), "观察摘要应进提示词");
        assertTrue(p.contains("JSON"), "输出契约应进提示词");
    }
}
