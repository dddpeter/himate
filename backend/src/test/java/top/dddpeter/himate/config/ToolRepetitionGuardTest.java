package top.dddpeter.himate.config;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import org.junit.jupiter.api.Test;
import top.dddpeter.himate.llm.ToolLoopAbortedError;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ToolRepetitionGuard 单测（2026-12-08 飞书死循环事故）：
 * 同参连击前 N 次放行、超限拦截且不再真实执行、换参/换工具/换会话/超窗重置、
 * execute() 旧路径同口径、拦截指引带完整行为链（换路→写脚本→收尾）。
 */
class ToolRepetitionGuardTest {

    /** 计数桩：记录真实执行次数，返回固定结果。 */
    private record CountingDelegate(ToolExecutionResult result, AtomicInteger executions) implements ToolExecutor {
        @Override
        public String execute(ToolExecutionRequest req, Object mem) {
            executions.incrementAndGet();
            return result.resultText();
        }

        @Override
        public ToolExecutionResult executeWithContext(ToolExecutionRequest req, InvocationContext ctx) {
            executions.incrementAndGet();
            return result;
        }
    }

    private static ToolExecutionRequest req(String name, String args) {
        return ToolExecutionRequest.builder().id("1").name(name).arguments(args).build();
    }

    private static InvocationContext context(String memoryId) {
        return InvocationContext.builder()
                .invocationId(UUID.randomUUID())
                .timestampNow()
                .chatMemoryId(memoryId)
                .build();
    }

    @Test
    void 同参前两次放行第三次拦截且不再真实执行() {
        AtomicInteger executions = new AtomicInteger();
        CountingDelegate delegate = new CountingDelegate(
                ToolExecutionResult.builder().resultText("").build(), executions);
        ToolRepetitionGuard guard = new ToolRepetitionGuard(delegate);

        ToolExecutionResult r1 = guard.executeWithContext(req("executeCommand", "{\"command\":\"git log\"}"),
                context("sess-1"));
        ToolExecutionResult r2 = guard.executeWithContext(req("executeCommand", "{\"command\":\"git log\"}"),
                context("sess-1"));
        ToolExecutionResult r3 = guard.executeWithContext(req("executeCommand", "{\"command\":\"git log\"}"),
                context("sess-1"));
        ToolExecutionResult r4 = guard.executeWithContext(req("executeCommand", "{\"command\":\"git log\"}"),
                context("sess-1"));

        assertAll(
                () -> assertFalse(r1.isError()),
                () -> assertFalse(r2.isError()),
                () -> assertEquals(2, executions.get(), "第 3 次起不得真实执行"),
                () -> assertTrue(r3.isError(), "第 3 次同参调用应被拦截"),
                () -> assertTrue(r3.resultText().contains("重复调用熔断")),
                () -> assertTrue(r3.resultText().contains("第 3 次")),
                () -> assertTrue(r4.isError(), "无视指引继续重发应继续拦截"),
                () -> assertTrue(r4.resultText().contains("第 4 次"), "拦截计数继续累加"),
                () -> assertEquals(2, executions.get(), "拦截不产生真实执行"));
    }

    @Test
    void 第二次同结果放行但附建议式提醒() {
        AtomicInteger executions = new AtomicInteger();
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new CountingDelegate(
                ToolExecutionResult.builder().resultText("ok").build(), executions));
        ToolExecutionRequest request = req("readFile", "{\"path\":\"a.md\"}");
        String sess = "sess-adv";

        ToolExecutionResult r1 = guard.executeWithContext(request, context(sess));
        ToolExecutionResult r2 = guard.executeWithContext(request, context(sess));

        assertAll(
                () -> assertFalse(r1.resultText().contains("重复调用提醒"), "首次调用不打扰"),
                () -> assertFalse(r2.isError(), "提醒不是错误，照常放行"),
                () -> assertTrue(r2.resultText().startsWith("ok"), "原结果保留在前"),
                () -> assertTrue(r2.resultText().contains("重复调用提醒"), "第二次同结果附提醒"),
                () -> assertEquals(2, executions.get()));

        // execute() 旧路径同口径
        ToolRepetitionGuard guard2 = new ToolRepetitionGuard(new CountingDelegate(
                ToolExecutionResult.builder().resultText("ok").build(), new AtomicInteger()));
        guard2.execute(request, sess);
        assertTrue(guard2.execute(request, sess).contains("重复调用提醒"));
    }

    @Test
    void json结果不附提醒() {
        ToolExecutor json = (req, mem) -> "{\"ok\":true}";
        ToolRepetitionGuard guard = new ToolRepetitionGuard(json);
        ToolExecutionRequest request = req("someTool", "{\"q\":\"x\"}");
        String sess = "sess-json";
        guard.execute(request, sess);
        String second = guard.execute(request, sess);
        assertTrue(second.startsWith("{"), "JSON 结果保持可解析");
        assertFalse(second.contains("重复调用提醒"), "JSON 结果不追加提醒");
    }

    @Test
    void 结果不同时不附提醒() {
        AtomicInteger n = new AtomicInteger();
        ToolExecutor varying = new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest req, Object mem) {
                return "run-" + n.incrementAndGet();
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest req, InvocationContext ctx) {
                return ToolExecutionResult.builder().resultText("run-" + n.incrementAndGet()).build();
            }
        };
        ToolRepetitionGuard guard = new ToolRepetitionGuard(varying);
        ToolExecutionRequest request = req("executeCommand", "{\"command\":\"mvn test\"}");
        for (int i = 0; i < 4; i++) {
            assertFalse(guard.executeWithContext(request, context("sess-vary")).resultText()
                    .contains("重复调用提醒"), "编辑-测试循环结果每次不同，不该提醒");
        }
    }

    @Test
    void 引导给足后升级终止回合() {
        AtomicInteger executions = new AtomicInteger();
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new CountingDelegate(
                ToolExecutionResult.builder().resultText("ok").build(), executions));
        ToolExecutionRequest request = req("executeCommand", "{\"command\":\"git log\"}");
        String sess = "sess-1";

        // count 1-2 放行，3-6 拦截给引导（MAX_IDENTICAL_CALLS=2 + ABORT_AFTER_BLOCKED=4），
        // count=7 升级抛 ToolLoopAbortedError 终止回合
        guard.executeWithContext(request, context(sess));
        guard.executeWithContext(request, context(sess));
        for (int i = 3; i <= 6; i++) {
            ToolExecutionResult blocked = guard.executeWithContext(request, context(sess));
            assertTrue(blocked.isError(), "count=" + i + " 应拦截给引导");
        }

        ToolLoopAbortedError thrown = assertThrows(ToolLoopAbortedError.class,
                () -> guard.executeWithContext(request, context(sess)));
        assertAll(
                () -> assertEquals(2, executions.get(), "全程不得再真实执行"),
                () -> assertEquals("executeCommand", thrown.toolName()),
                () -> assertEquals(7, thrown.count()));
    }

    @Test
    void 升级终止后连击状态清零给续跑留干净起点() {
        AtomicInteger executions = new AtomicInteger();
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new CountingDelegate(
                ToolExecutionResult.builder().resultText("ok").build(), executions));
        ToolExecutionRequest request = req("executeCommand", "{\"command\":\"git log\"}");
        String sess = "sess-1";

        for (int i = 0; i < 7; i++) {
            try {
                guard.executeWithContext(request, context(sess));
            } catch (ToolLoopAbortedError expected) {
                // count=7 处升级终止
            }
        }
        ToolExecutionResult fresh = guard.executeWithContext(request, context(sess));

        assertAll(
                () -> assertFalse(fresh.isError(), "终止后同会话同参首调应放行（断点续跑场景）"),
                () -> assertEquals(3, executions.get(), "清零后重新计数：本次真实执行 +2 待续"));
    }

    @Test
    void execute旧路径同样升级终止() {
        AtomicInteger executions = new AtomicInteger();
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new CountingDelegate(
                ToolExecutionResult.builder().resultText("ok").build(), executions));
        ToolExecutionRequest request = req("executeCommand", "{\"a\":1}");
        String sess = "sess-1";

        guard.execute(request, sess);
        guard.execute(request, sess);
        for (int i = 3; i <= 6; i++) {
            String text = guard.execute(request, sess);
            assertTrue(text.contains("重复调用熔断"), "count=" + i + " 应拦截给引导");
        }

        assertThrows(ToolLoopAbortedError.class, () -> guard.execute(request, sess));
        assertEquals(2, executions.get());
    }

    @Test
    void 换参数重置计数() {
        AtomicInteger executions = new AtomicInteger();
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new CountingDelegate(
                ToolExecutionResult.builder().resultText("ok").build(), executions));
        String sess = "sess-1";

        guard.executeWithContext(req("executeCommand", "{\"command\":\"a\"}"), context(sess));
        guard.executeWithContext(req("executeCommand", "{\"command\":\"a\"}"), context(sess));
        ToolExecutionResult retry = guard.executeWithContext(req("executeCommand", "{\"command\":\"b\"}"),
                context(sess));

        assertAll(
                () -> assertFalse(retry.isError(), "参数有变化=新签名，重新计数放行"),
                () -> assertEquals(3, executions.get()));
    }

    @Test
    void 换工具重置计数() {
        AtomicInteger executions = new AtomicInteger();
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new CountingDelegate(
                ToolExecutionResult.builder().resultText("ok").build(), executions));
        String sess = "sess-1";

        guard.executeWithContext(req("executeCommand", "{\"a\":1}"), context(sess));
        guard.executeWithContext(req("executeCommand", "{\"a\":1}"), context(sess));
        ToolExecutionResult other = guard.executeWithContext(req("webSearch", "{\"a\":1}"), context(sess));

        assertAll(
                () -> assertFalse(other.isError(), "换工具即换签名，放行"),
                () -> assertEquals(3, executions.get()));
    }

    @Test
    void 会话间互相隔离() {
        AtomicInteger executions = new AtomicInteger();
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new CountingDelegate(
                ToolExecutionResult.builder().resultText("ok").build(), executions));

        guard.executeWithContext(req("executeCommand", "{\"a\":1}"), context("sess-1"));
        guard.executeWithContext(req("executeCommand", "{\"a\":1}"), context("sess-1"));
        ToolExecutionResult fresh = guard.executeWithContext(req("executeCommand", "{\"a\":1}"),
                context("sess-2"));

        assertAll(
                () -> assertFalse(fresh.isError(), "另一会话的同参首次调用不受连击影响"),
                () -> assertEquals(3, executions.get()));
    }

    @Test
    void 参数空白归一同签名() {
        AtomicInteger executions = new AtomicInteger();
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new CountingDelegate(
                ToolExecutionResult.builder().resultText("ok").build(), executions));
        String sess = "sess-1";

        guard.executeWithContext(req("executeCommand", "{\"a\":1}"), context(sess));
        guard.executeWithContext(req("executeCommand", "{ \"a\" : 1 }"), context(sess));
        ToolExecutionResult third = guard.executeWithContext(req("executeCommand", "  {\"a\":1}  "),
                context(sess));

        assertAll(
                () -> assertTrue(third.isError(), "排版不同的同内容参数应视为同一签名"),
                () -> assertEquals(2, executions.get()));
    }

    @Test
    void 超窗重置计数() {
        AtomicInteger executions = new AtomicInteger();
        AtomicLong clock = new AtomicLong(1_000_000L);
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new CountingDelegate(
                ToolExecutionResult.builder().resultText("ok").build(), executions), clock::get);
        String sess = "sess-1";

        guard.executeWithContext(req("executeCommand", "{\"a\":1}"), context(sess));
        guard.executeWithContext(req("executeCommand", "{\"a\":1}"), context(sess));
        clock.addAndGet(ToolRepetitionGuard.STREAK_WINDOW_MS + 1);
        ToolExecutionResult later = guard.executeWithContext(req("executeCommand", "{\"a\":1}"), context(sess));

        assertAll(
                () -> assertFalse(later.isError(), "超窗后视为新一轮意图，放行"),
                () -> assertEquals(3, executions.get()));
    }

    @Test
    void execute旧路径同口径拦截() {
        AtomicInteger executions = new AtomicInteger();
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new CountingDelegate(
                ToolExecutionResult.builder().resultText("ok").build(), executions));
        String sess = "sess-1";

        String r1 = guard.execute(req("executeCommand", "{\"a\":1}"), sess);
        String r2 = guard.execute(req("executeCommand", "{\"a\":1}"), sess);
        String r3 = guard.execute(req("executeCommand", "{\"a\":1}"), sess);

        assertAll(
                () -> assertEquals("ok", r1),
                () -> assertTrue(r2.startsWith("ok") && r2.contains("重复调用提醒"),
                        "第二次同结果放行但附建议式提醒"),
                () -> assertTrue(r3.contains("重复调用熔断"), "旧路径同样拦截"),
                () -> assertEquals(2, executions.get()));
    }

    @Test
    void 拦截指引携带完整行为链() {
        String text = ToolRepetitionGuard.blockGuidance("executeCommand", 3);

        assertAll(
                () -> assertTrue(text.contains("修正参数")),
                () -> assertTrue(text.contains("改用其他工具或命令")),
                () -> assertTrue(text.contains("写脚本")),
                () -> assertTrue(text.contains("收尾作答")),
                () -> assertTrue(text.contains("向用户如实说明")));
    }

    @Test
    void 空请求与空会话直接放行() {
        AtomicInteger executions = new AtomicInteger();
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new CountingDelegate(
                ToolExecutionResult.builder().resultText("ok").build(), executions));

        ToolExecutionResult r = guard.executeWithContext(req("t", "{}"), null);
        String s = guard.execute(null, "sess-1");

        assertAll(
                () -> assertFalse(r.isError(), "无会话无状态可计，放行"),
                () -> assertEquals("ok", s, "空请求放行走 delegate"),
                () -> assertEquals(2, executions.get()));
    }

    @Test
    void 结果不同不熔断_编辑测试循环不误杀() {
        AtomicInteger executions = new AtomicInteger();
        // 每次真实执行返回不同结果（模拟「改了代码重跑同一命令」：输出随修复变化）
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest req, Object mem) {
                return "run-" + executions.incrementAndGet();
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest req, InvocationContext ctx) {
                return ToolExecutionResult.builder().resultText("run-" + executions.incrementAndGet()).build();
            }
        });
        ToolExecutionRequest request = req("executeCommand", "{\"command\":\"mvn test\"}");
        String sess = "sess-1";

        for (int i = 0; i < 10; i++) {
            ToolExecutionResult r = guard.executeWithContext(request, context(sess));
            assertFalse(r.isError(), "第 " + (i + 1) + " 次结果都不同，不得拦截编辑-测试循环");
        }
        assertEquals(10, executions.get(), "同签名不同结果全程放行");
    }

    @Test
    void 键序漂移同签名_漂移不绕过熔断() {
        AtomicInteger executions = new AtomicInteger();
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new CountingDelegate(
                ToolExecutionResult.builder().resultText("ok").build(), executions));
        String sess = "sess-1";

        guard.executeWithContext(req("t", "{\"b\":2,\"a\":1}"), context(sess));
        guard.executeWithContext(req("t", "{\"a\":1,\"b\":2}"), context(sess));
        ToolExecutionResult third = guard.executeWithContext(req("t", "{ \"a\": 1, \"b\": 2 }"), context(sess));

        assertAll(
                () -> assertTrue(third.isError(), "键序漂移应归一为同一签名，第 3 次拦截"),
                () -> assertEquals(2, executions.get()));
    }

    @Test
    void 同结果死循环拦截后超窗恢复放行() {
        AtomicInteger executions = new AtomicInteger();
        AtomicLong clock = new AtomicLong(1_000_000L);
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new CountingDelegate(
                ToolExecutionResult.builder().resultText("ok").build(), executions), clock::get);
        ToolExecutionRequest request = req("t", "{}");
        String sess = "sess-1";

        guard.executeWithContext(request, context(sess));
        guard.executeWithContext(request, context(sess));
        ToolExecutionResult blocked = guard.executeWithContext(request, context(sess));
        clock.addAndGet(ToolRepetitionGuard.STREAK_WINDOW_MS + 1);
        ToolExecutionResult later = guard.executeWithContext(request, context(sess));

        assertAll(
                () -> assertTrue(blocked.isError(), "两次同结果后第 3 次预判重放拦截"),
                () -> assertFalse(later.isError(), "超窗视为新一轮意图，放行"),
                () -> assertEquals(3, executions.get()));
    }

    // ==================== 2026-12-11 三轮失效修复 ====================

    /** 构造 executeCommand 的 JSON 参数（命令里含反斜杠，手拼转义易错，统一走序列化）。 */
    private static String cmdRequest(String command) {
        return com.alibaba.fastjson2.JSON.toJSONString(java.util.Map.of("command", command));
    }

    private static final String DIR = "D:\\code\\himate\\backend";
    private static final String CORE = "mvn test -Dtest=DocumentToolsTest "
            + "-DargLine=-Djava.io.tmpdir=D:/code/himate/backend/target";

    @Test
    void 命令主体归一_只抹外壳差异保留参数差异() {
        String plain = ToolRepetitionGuard.normalizeCommand("cd " + DIR + " && " + CORE);
        String quoted = ToolRepetitionGuard.normalizeCommand("cd \"" + DIR + "\" && " + CORE);
        String ps = ToolRepetitionGuard.normalizeCommand("powershell -Command \"cd '" + DIR + "'; " + CORE + "\"");
        String psPipe = ToolRepetitionGuard.normalizeCommand(
                "powershell -Command \"cd '" + DIR + "'; " + CORE
                        + " 2>&1 | Out-File -FilePath 'x.log' -Encoding utf8\"");
        String withQ = ToolRepetitionGuard.normalizeCommand(CORE + " -q");

        assertAll(
                () -> assertEquals(plain, quoted, "cd 引号差异归一"),
                () -> assertEquals(plain, ps, "powershell 外壳归一"),
                () -> assertEquals(plain, psPipe, "2>&1 与 Out-File 管道归一"),
                () -> assertNotEquals(plain, withQ, "命令主体的参数差异必须保留——换参数是真换路"));
    }

    @Test
    void 换shell包装不改签名_微变体重放同拦() {
        AtomicInteger executions = new AtomicInteger();
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new CountingDelegate(
                ToolExecutionResult.builder().resultText("").build(), executions));
        String sess = "sess-1";
        // 事故样本（会话 1796989600269-5t7sc2）：同一条 mvn test 的四种外壳，旧签名各不相同 → 各自 count=1 永不达标
        String[] variants = {
                cmdRequest("cd " + DIR + " && " + CORE),
                cmdRequest("cd \"" + DIR + "\" && " + CORE),
                cmdRequest("powershell -Command \"cd '" + DIR + "'; " + CORE + "\""),
                cmdRequest("powershell -Command \"cd '" + DIR + "'; " + CORE + " 2>&1 | Out-File -FilePath 'x.log'\""),
        };
        guard.executeWithContext(req("executeCommand", variants[0]), context(sess));
        guard.executeWithContext(req("executeCommand", variants[1]), context(sess));
        ToolExecutionResult third = guard.executeWithContext(req("executeCommand", variants[2]), context(sess));
        ToolExecutionResult fourth = guard.executeWithContext(req("executeCommand", variants[3]), context(sess));

        assertAll(
                () -> assertEquals(2, executions.get(), "第 3 种外壳起不得再真实执行"),
                () -> assertTrue(third.isError(), "第 3 种外壳应拦截"),
                () -> assertTrue(third.resultText().contains("实质相同"), "拦截文案点明「换包装也算同一条命令」"),
                () -> assertTrue(fourth.isError(), "继续换外壳继续拦"));
    }

    @Test
    void 交错重放不清零_窗口内按签名累计() {
        AtomicInteger executions = new AtomicInteger();
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new CountingDelegate(
                ToolExecutionResult.builder().resultText("").build(), executions));
        String sess = "sess-1";
        // 事故模式：测试 → 读报告 → 测试 → 读报告（A B A B），旧实现每次换签名把对方计数清零
        ToolExecutionRequest test = req("executeCommand", cmdRequest("cd " + DIR + " && " + CORE));
        ToolExecutionRequest read = req("executeCommand", cmdRequest("cat target/surefire-reports/X.txt"));

        guard.executeWithContext(test, context(sess));
        guard.executeWithContext(read, context(sess));
        guard.executeWithContext(test, context(sess));
        guard.executeWithContext(read, context(sess));
        ToolExecutionResult blocked = guard.executeWithContext(test, context(sess));

        assertAll(
                () -> assertTrue(blocked.isError(), "交错重放不得重置计数"),
                () -> assertEquals(4, executions.get(), "A1 A2 B1 B2 真实执行，A 第 3 次被拦"));
    }

    @Test
    void 耗时字段不同的同结果仍算重放() {
        AtomicInteger executions = new AtomicInteger();
        // executeCommand 返回里 durationMs 每次都变：不剥掉的话结果指纹永远不同，熔断形同虚设
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest req, Object mem) {
                return "";
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest req, InvocationContext ctx) {
                int n = executions.incrementAndGet();
                return ToolExecutionResult.builder().resultText("exitCode: 0\ndurationMs: " + (120 + n * 37)
                        + "\nshell: bash\n--- stdout ---\n(空)").build();
            }
        });
        ToolExecutionRequest request = req("executeCommand", cmdRequest("echo hi"));
        String sess = "sess-1";

        guard.executeWithContext(request, context(sess));
        guard.executeWithContext(request, context(sess));
        ToolExecutionResult third = guard.executeWithContext(request, context(sess));

        assertAll(
                () -> assertTrue(third.isError(), "耗时不同但结果实质相同 → 判重放"),
                () -> assertEquals(2, executions.get()));
    }

    @Test
    void 轮询工具豁免弱熔断硬上限_同结果仍受连击熔断() {
        AtomicInteger executions = new AtomicInteger();
        // 2026-12-18 事故：checkJob 查后台任务，「仍在运行（已等待 N 秒）」每次 N 不同 → 指纹永远不同，
        // 弱熔断硬上限成了唯一触发路径；归一后同结果连击熔断照拦（第 3 次起拦截，不再真实执行）
        ToolRepetitionGuard guard = new ToolRepetitionGuard(new ToolExecutor() {
            @Override
            public String execute(ToolExecutionRequest req, Object mem) {
                return "";
            }

            @Override
            public ToolExecutionResult executeWithContext(ToolExecutionRequest req, InvocationContext ctx) {
                int n = executions.incrementAndGet();
                return ToolExecutionResult.builder().resultText("仍在运行（已等待 " + n * 5 + " 秒）：npm run build").build();
            }
        });
        ToolExecutionRequest request = req("checkJob", "{\"jobId\":\"j1\"}");
        String sess = "sess-1";

        for (int i = 0; i < ToolRepetitionGuard.ABORT_COUNT_HARD_LIMIT + 3; i++) {
            ToolExecutionResult r = guard.executeWithContext(request, context(sess));
            if (i < 2) {
                assertFalse(r.isError(), "前两次真实执行（第 " + (i + 1) + " 次）");
            } else {
                assertTrue(r.isError(), "同结果连击第 " + (i + 1) + " 次起拦截，不真实执行");
            }
        }
        assertEquals(2, executions.get(), "只有前两次真实执行");
    }

    @Test
    void 指纹剥掉耗时与时间戳() {
        String a = "exitCode: 0\ndurationMs: 120\n[2026-12-11 21:18:06.111] ok";
        String b = "exitCode: 0\ndurationMs: 999\n[2026-12-12 08:00:01.222] ok";
        String fail = "exitCode: 1\ndurationMs: 120";
        assertAll(
                () -> assertEquals(ToolRepetitionGuard.fingerprint(a), ToolRepetitionGuard.fingerprint(b),
                        "耗时/时间戳差异不得影响指纹"),
                () -> assertNotEquals(ToolRepetitionGuard.fingerprint(a), ToolRepetitionGuard.fingerprint(fail),
                        "退出码不同是不同结果"),
                () -> assertEquals("", ToolRepetitionGuard.fingerprint(null)));
    }
}
