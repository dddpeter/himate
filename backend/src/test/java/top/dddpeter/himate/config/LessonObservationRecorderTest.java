package top.dddpeter.himate.config;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.mockito.Mockito;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.LessonObservationStore;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 教训观察捕获层单测（PLAN-LESSON-PIPELINE 阶段 1）：三挂点（工具报错/用户纠正/测试红绿）
 * 各自落库口径、同签名错误→修复配对、旁路容错（写失败不影响对话）。
 */
class LessonObservationRecorderTest {

    @TempDir
    Path tempDir;

    private LessonObservationStore newStore() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new LessonObservationStore(jdbc);
    }

    private static LessonObservationRecorder recorder(LessonObservationStore store) {
        return new LessonObservationRecorder(store);
    }

    private static ToolExecutionRequest request(String name, String arguments) {
        return ToolExecutionRequest.builder().id("call-1").name(name).arguments(arguments).build();
    }

    private static InvocationContext context(Object memoryId) {
        return InvocationContext.builder()
                .interfaceName("HiMateAssistant")
                .methodName("chat")
                .methodArguments(List.of())
                .chatMemoryId(memoryId)
                .invocationId(UUID.randomUUID())
                .build();
    }

    private static ToolExecutionResult text(String resultText, boolean error) {
        return ToolExecutionResult.builder().resultText(resultText).isError(error).build();
    }

    @Test
    void 工具报错异常超时均落TOOL_ERROR观察() {
        LessonObservationStore store = newStore();
        LessonObservationRecorder rec = recorder(store);
        // isError=true 的真实报错
        ToolExecutor errTool = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest req, Object memoryId) {
                return "boom";
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest req, InvocationContext ctx) {
                return text("java.io.FileNotFoundException: src/Main.java", true);
            }
        };
        LessonObservationRecorder.observe(rec, errTool)
                .executeWithContext(request("read_file", "{\"path\":\"src/Main.java\"}"), context("s1"));
        // 异常抛出（透传且落观察）
        ToolExecutor throwing = (req, memoryId) -> {
            throw new IllegalStateException("连接拒绝");
        };
        assertThrows(IllegalStateException.class, () -> LessonObservationRecorder.observe(rec, throwing)
                .executeWithContext(request("web_fetch", "{}"), context("s1")));
        // MCP 超时：isError=false 的普通文本（口径同 ToolCallStatsExecutor/McpToolGuard）
        ToolExecutor timeout = (req, memoryId) -> McpToolGuard.TIMEOUT_MARKER + " 后端无响应";
        LessonObservationRecorder.observe(rec, timeout)
                .executeWithContext(request("fetch", "{}"), context("s1"));

        List<Map<String, Object>> rows = store.listBySession("s1");
        assertEquals(3, rows.size(), "三条报错各落一条 TOOL_ERROR");
        assertEquals("TOOL_ERROR", rows.get(0).get("kind"));
        assertEquals("read_file", rows.get(0).get("tool_name"));
        assertEquals("FILE_NOT_FOUND",
                com.alibaba.fastjson2.JSON.parseObject((String) rows.get(0).get("payload_json")).get("category"));
        assertEquals("TOOL_ERROR", rows.get(1).get("kind"), "异常抛出同样落观察");
        assertEquals("TOOL_ERROR", rows.get(2).get("kind"), "超时文本标记同样落观察");
        assertEquals("TIMEOUT",
                com.alibaba.fastjson2.JSON.parseObject((String) rows.get(2).get("payload_json")).get("category"));
    }

    @Test
    void 红信号文本落TEST_SIGNAL观察() {
        LessonObservationStore store = newStore();
        LessonObservationRecorder rec = recorder(store);
        ToolExecutor red = (req, ctx) -> null;
        ToolExecutor maven = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest req, Object memoryId) {
                return "done";
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest req, InvocationContext ctx) {
                return text("[INFO] BUILD FAILURE\n[ERROR] Tests run: 3, Failures: 1, Errors: 0", false);
            }
        };
        LessonObservationRecorder.observe(rec, maven)
                .executeWithContext(request("executeCommand", "{\"command\":\"mvn test\"}"), context("s2"));
        ToolExecutor npm = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest req, Object memoryId) {
                return "done";
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest req, InvocationContext ctx) {
                return text("npm ERR! code ELIFECYCLE", false);
            }
        };
        LessonObservationRecorder.observe(rec, npm)
                .executeWithContext(request("executeCommand", "{\"command\":\"npm run build\"}"), context("s2"));

        List<Map<String, Object>> rows = store.listBySession("s2");
        assertEquals(2, rows.size(), "mvn BUILD FAILURE 与 npm ERR! 各一条红信号");
        assertEquals("TEST_SIGNAL", rows.get(0).get("kind"));
        assertEquals("TEST_SIGNAL", rows.get(1).get("kind"));
        assertTrue(com.alibaba.fastjson2.JSON.parseObject((String) rows.get(0).get("payload_json"))
                .getBooleanValue("red"), "payload 带 red=true 标记");
        assertEquals(0, rows.get(0).get("resolved"), "红信号观察默认未配对");
    }

    @Test
    void 同签名后续成功配对最新一条错误() {
        LessonObservationStore store = newStore();
        LessonObservationRecorder rec = recorder(store);
        ToolExecutor failing = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest req, Object memoryId) {
                return "boom";
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest req, InvocationContext ctx) {
                return text("权限拒绝", true);
            }
        };
        ToolExecutor ok = (req, memoryId) -> "done";
        ToolExecutor failObserved = LessonObservationRecorder.observe(rec, failing);
        ToolExecutor okObserved = LessonObservationRecorder.observe(rec, ok);
        // 同签名连错两次（最新一条才该被配对），随后同签名成功一次
        failObserved.executeWithContext(request("shell", "{\"command\":\"ls\"}"), context("s3"));
        failObserved.executeWithContext(request("shell", "{\"command\":\"ls\"}"), context("s3"));
        String fixed = okObserved.executeWithContext(request("shell", "{\"command\":\"ls\"}"), context("s3")).resultText();
        assertEquals("done", fixed, "观察层不改变执行结果");

        List<Map<String, Object>> rows = store.listBySession("s3");
        assertEquals(2, rows.size());
        assertEquals(0, rows.get(0).get("resolved"), "旧错误保持未配对");
        assertEquals(1, rows.get(1).get("resolved"), "最新一条错误被成功配对");
        assertNotNull(rows.get(1).get("pair_ts"), "配对行带 pair_ts");
        assertEquals(2, store.countBySession("s3"), "计数含全部观察（配对不删行）");
    }

    @Test
    void 不同签名成功不配对() {
        LessonObservationStore store = newStore();
        LessonObservationRecorder rec = recorder(store);
        ToolExecutor failing = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest req, Object memoryId) {
                return "boom";
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest req, InvocationContext ctx) {
                return text("失败", true);
            }
        };
        ToolExecutor ok = (req, memoryId) -> "done";
        LessonObservationRecorder.observe(rec, failing)
                .executeWithContext(request("shell", "{\"command\":\"ls\"}"), context("s4"));
        LessonObservationRecorder.observe(rec, ok)
                .executeWithContext(request("shell", "{\"command\":\"pwd\"}"), context("s4"));

        List<Map<String, Object>> rows = store.listBySession("s4");
        assertEquals(1, rows.size());
        assertEquals(0, rows.get(0).get("resolved"), "不同签名的成功不配对（只是普通成功）");
    }

    @Test
    void executeCommand换外壳重发按命令族归一配对() {
        LessonObservationStore store = newStore();
        LessonObservationRecorder rec = recorder(store);
        ToolExecutor failing = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest req, Object memoryId) {
                return "boom";
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest req, InvocationContext ctx) {
                return text("系统找不到指定的路径", true);
            }
        };
        ToolExecutor ok = (req, memoryId) -> "BUILD SUCCESS";
        LessonObservationRecorder.observe(rec, failing)
                .executeWithContext(request("executeCommand", "{\"command\":\"grep foo\"}"), context("s5"));
        // 换 cd 前缀 + 双空格外壳重发同一命令：ToolRepetitionGuard 的命令族归一口径下是同签名
        LessonObservationRecorder.observe(rec, ok)
                .executeWithContext(request("executeCommand",
                        "{\"command\":\"cd /d/code && grep  foo\"}"), context("s5"));

        List<Map<String, Object>> rows = store.listBySession("s5");
        assertEquals(1, rows.size(), "修复后成功不落新观察");
        assertEquals(1, rows.get(0).get("resolved"), "换外壳重发同命令族 → 配对成功");
        assertEquals("executeCommand", rows.get(0).get("tool_name"));
    }

    @Test
    void 用户纠正命中落观察带消息锚点() {
        LessonObservationStore store = newStore();
        LessonObservationRecorder rec = recorder(store);

        rec.maybeRecordUserCorrection("s6", "这个写法不对，应该是用方案 B", "msg-9", "asst-8");
        rec.maybeRecordUserCorrection("s6", "帮我继续跑测试", null, null);

        List<Map<String, Object>> rows = store.listBySession("s6");
        assertEquals(1, rows.size(), "正常消息不落观察，纠正启发词命中才落");
        assertEquals("USER_CORRECTION", rows.get(0).get("kind"));
        assertNull(rows.get(0).get("tool_name"), "用户纠正观察无工具名");
        var payload = com.alibaba.fastjson2.JSON.parseObject((String) rows.get(0).get("payload_json"));
        assertTrue(((String) payload.get("messageHead")).contains("应该是用方案 B"));
        assertEquals("msg-9", payload.get("userMessageId"), "蒸馏阶段取上下文的消息锚点");
        assertEquals("asst-8", payload.get("prevAssistantId"));
    }

    @Test
    void 重新开始不触发纠正启发() {
        LessonObservationStore store = newStore();
        LessonObservationRecorder rec = recorder(store);

        rec.maybeRecordUserCorrection("s7", "我们重新开始吧，换个话题", null, null);
        rec.maybeRecordUserCorrection("s7", "重新跑一遍测试", null, null);

        assertEquals(1, store.countBySession("s7"), "「重新开始」豁免，「重新跑」命中");
    }

    @Test
    void 写库异常不影响工具结果() {
        LessonObservationStore bad = Mockito.mock(LessonObservationStore.class);
        Mockito.doThrow(new RuntimeException("db down")).when(bad).record(
                Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any());
        LessonObservationRecorder rec = recorder(bad);
        ToolExecutor failing = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest req, Object memoryId) {
                return "boom";
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest req, InvocationContext ctx) {
                return text("报错", true);
            }
        };
        ToolExecutor ok = (req, memoryId) -> "done";
        // 报错路径写库失败：结果原样返回（旁路容错铁律）
        assertEquals("报错", LessonObservationRecorder.observe(rec, failing)
                .executeWithContext(request("shell", "{}"), context("s8")).resultText());
        // 成功路径 markResolved 等写库同样吞异常
        assertEquals("done", LessonObservationRecorder.observe(rec, ok)
                .executeWithContext(request("shell", "{}"), context("s8")).resultText());
    }

    @Test
    void recorder为null时包装原样透传() {
        ToolExecutor inner = (req, memoryId) -> "ok";
        assertSame(inner, LessonObservationRecorder.observe(null, inner), "null 记录器零包装零开销");
    }
}
