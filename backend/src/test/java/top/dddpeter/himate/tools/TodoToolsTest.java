package top.dddpeter.himate.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import top.dddpeter.himate.db.TodoStore;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * todo_write 解析/校验/渲染单测：全量替换语义下的合法性边界（对应类 {@link TodoTools} 纯函数）。
 */
class TodoToolsTest {

    private final ObjectMapper json = new ObjectMapper();

    private List<TodoStore.TodoItem> parse(String s) {
        return TodoTools.parse(json, s);
    }

    @Test
    void 合法清单全字段解析() {
        List<TodoStore.TodoItem> items = parse("""
                [{"content":"评估吸收可行性","status":"completed","priority":"high"},
                 {"content":"重写 TodoTools","status":"in_progress","priority":"medium"},
                 {"content":"编译验证"}]""");
        assertEquals(3, items.size());
        assertEquals("completed", items.get(0).status());
        assertEquals("high", items.get(0).priority());
        assertEquals("in_progress", items.get(1).status());
        assertEquals("编译验证", items.get(2).content());
        assertEquals("pending", items.get(2).status(), "缺省 status 落 pending");
        assertNull(items.get(2).priority(), "缺省 priority 落 null");
    }

    @Test
    void 空数组即清空且合法() {
        assertTrue(parse("[]").isEmpty());
    }

    @Test
    void 非法JSON与非数组拒绝() {
        assertThrows(IllegalArgumentException.class, () -> parse("not json"));
        assertThrows(IllegalArgumentException.class, () -> parse("{\"content\":\"x\"}"));
        assertThrows(IllegalArgumentException.class, () -> parse("   "));
        assertThrows(IllegalArgumentException.class, () -> parse(null));
    }

    // ==================== 宽容解析（2026-12-25 Task 别名报错：裸键对象字面量） ====================

    /**
     * 事故样例：模型传了 [{content:...}]（裸键，非标准 JSON）——Jackson 严格模式在
     * column 3（裸 c）直接炸出「todos 必须是 JSON 数组字符串」。宽容层应将其解析成功。
     */
    @Test
    void 裸键对象字面量宽容解析() {
        List<TodoStore.TodoItem> items = parse(
                "[{content:'第一步', status:'pending'}, {content:'第二步'}]");
        assertEquals(2, items.size());
        assertEquals("第一步", items.get(0).content());
        assertEquals("pending", items.get(0).status());
        assertEquals("第二步", items.get(1).content());
        assertEquals("pending", items.get(1).status());
    }

    @Test
    void markdown围栏与todos包装宽容解析() {
        // 层 0 + 层 2：围栏包裹 + {"todos":[...]} 对象包装
        List<TodoStore.TodoItem> wrapped = parse("""
                {"todos":[{"content":"排查透传校验","status":"in_progress"}]}""");
        assertEquals(1, wrapped.size());
        assertEquals("排查透传校验", wrapped.get(0).content());
        assertEquals("in_progress", wrapped.get(0).status());

        // 围栏 + 标准 JSON
        List<TodoStore.TodoItem> fenced = parse("```json\n[{\"content\":\"写单测\"}]\n```");
        assertEquals(1, fenced.size());
        assertEquals("写单测", fenced.get(0).content());
    }

    @Test
    void 尾逗号宽容解析() {
        List<TodoStore.TodoItem> items = parse(
                "[{\"content\":\"a\",\"status\":\"pending\",},{\"content\":\"b\",}]");
        assertEquals(2, items.size());
    }

    @Test
    void 宽容解析不放松硬校验() {
        // 裸键形态解析成功后，content/status 校验仍然生效
        assertThrows(IllegalArgumentException.class,
                () -> parse("[{content:'a', status:'doing'}]"),
                "宽容只解决解析，非法 status 照样拒");
        assertThrows(IllegalArgumentException.class,
                () -> parse("[{status:'pending'}]"),
                "宽容后缺 content 照样拒");
    }

    @Test
    void 全部降级失败仍报参数错误() {
        assertThrows(IllegalArgumentException.class,
                () -> parse("[{content: 第一步}]"),
                "裸值（未加引号的中文字符串）各层都救不了，维持报错让模型自纠");
    }

    // ============ 层 6：Java toString 形态（2026-12-29 实锤根因） ============
    // 工具形参是 String todosJson，模型把 todos 传成 JSON 数组时框架做 JSON→Java 映射，
    // 实际传进来的是 List.toString()：键值用等号、字符串不加引号。

    @Test
    void Java_List_toString形态宽容解析() {
        List<TodoStore.TodoItem> items = parse(
                "[{content=回退流光, id=f1, priority=high, status=completed}]");
        assertEquals(1, items.size());
        assertEquals("回退流光", items.get(0).content());
        assertEquals("completed", items.get(0).status());
    }

    @Test
    void Java_Map_toString形态宽容解析() {
        // 外层 Map.toString（模型连参数名一起塞进数组映射时）
        List<TodoStore.TodoItem> items = parse(
                "{todos=[{content=a, status=pending}, {content=b, status=pending}]}");
        assertEquals(2, items.size());
        assertEquals("a", items.get(0).content());
        assertEquals("b", items.get(1).content());
    }

    @Test
    void Java_toString含逗号等号与括号的内容不误伤() {
        // content 里含逗号、等号、方括号是常态——递归下降必须靠引号与深度切分
        List<TodoStore.TodoItem> items = parse(
                "[{content=改 a,b = c，加 [x] 和 {y}, status=pending}]");
        assertEquals(1, items.size());
        assertEquals("改 a,b = c，加 [x] 和 {y}", items.get(0).content());
    }

    @Test
    void Java_toString多项嵌套与中文标点() {
        List<TodoStore.TodoItem> items = parse(
                "[{content=第一项：改样式, id=s1, priority=high, status=completed},"
                        + " {content=第二项，含逗号, id=s2, priority=medium, status=pending},"
                        + " {content=第三项 [嵌套] {也嵌套}, id=s3, status=in_progress}]");
        assertEquals(3, items.size());
        assertEquals("第一项：改样式", items.get(0).content());
        assertEquals("第二项，含逗号", items.get(1).content());
        assertEquals("第三项 [嵌套] {也嵌套}", items.get(2).content());
        assertEquals("medium", items.get(1).priority());
    }

    @Test
    void Java_toString形态仍受硬校验约束() {
        assertThrows(IllegalArgumentException.class,
                () -> parse("[{content=a, status=doing}]"),
                "解析成功不放松 status 校验");
        assertThrows(IllegalArgumentException.class,
                () -> parse("[{status=pending}]"),
                "解析成功不放松 content 必填");
    }

    @Test
    void Java_toString_shapePrefixWithBrackets() {
        // 真实场景：content 以 [受阻] 开头（项目约定的受阻标记），方括号是内容不是结构
        List<TodoStore.TodoItem> items = parse(
                "[{content=[受阻] 静置 CPU 实测（基线 61.5%）需用户装包后执行, id=s9, status=pending}]");
        assertEquals(1, items.size());
        assertEquals("[受阻] 静置 CPU 实测（基线 61.5%）需用户装包后执行", items.get(0).content());
    }

    @Test
    void 非法JSON仍报参数错误() {
        // 第 6 层只认带 = 的 toString 形态，无 = 的畸形串仍维持原报错
        assertThrows(IllegalArgumentException.class, () -> parse("[{content 第一步}]"));
        assertThrows(IllegalArgumentException.class, () -> parse("不是 JSON 也不是 toString"));
        assertThrows(IllegalArgumentException.class, () -> parse("[]x"));
    }

    @Test
    void 缺content或空content拒绝() {
        assertThrows(IllegalArgumentException.class, () -> parse("[{\"status\":\"pending\"}]"));
        assertThrows(IllegalArgumentException.class, () -> parse("[{\"content\":\"   \"}]"));
        assertThrows(IllegalArgumentException.class, () -> parse("[null]"));
    }

    @Test
    void 非法status与priority拒绝() {
        assertThrows(IllegalArgumentException.class,
                () -> parse("[{\"content\":\"a\",\"status\":\"doing\"}]"));
        assertThrows(IllegalArgumentException.class,
                () -> parse("[{\"content\":\"a\",\"priority\":\"urgent\"}]"));
    }

    @Test
    void 进行中条数超上限拒绝且上限可配() {
        // 默认上限 4（PLAN-AUTO-PLAN-EXECUTE T5）：执行阶段同批派给子代理的条目可同时进行中
        String two = """
                [{"content":"a","status":"in_progress"},{"content":"b","status":"in_progress"}]""";
        assertEquals(2, parse(two).size(), "默认上限内通过");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> TodoTools.parse(json, two, 1));
        assertTrue(e.getMessage().contains("最多 1 条 in_progress"), e.getMessage());
        assertTrue(e.getMessage().contains("当前 2 条"), "错误信息指明原因与条数");

        String five = """
                [{"content":"a","status":"in_progress"},{"content":"b","status":"in_progress"},
                 {"content":"c","status":"in_progress"},{"content":"d","status":"in_progress"},
                 {"content":"e","status":"in_progress"}]""";
        IllegalArgumentException over = assertThrows(IllegalArgumentException.class, () -> parse(five));
        assertTrue(over.getMessage().contains("最多 4 条 in_progress"), over.getMessage());
    }

    @Test
    void 进行中上限无设置Bean时取默认值() {
        TodoTools tools = new TodoTools(null, json);
        assertEquals(top.dddpeter.himate.config.AgentTuningSettings.DEFAULT_TODO_MAX_IN_PROGRESS,
                tools.maxInProgress());
    }

    @Test
    void 超长内容与超条数拒绝() {
        String longContent = "长".repeat(1001);
        assertThrows(IllegalArgumentException.class,
                () -> parse("[{\"content\":\"" + longContent + "\"}]"));

        StringBuilder many = new StringBuilder("[");
        for (int i = 0; i < 101; i++) {
            if (i > 0) many.append(',');
            many.append("{\"content\":\"t").append(i).append("\"}");
        }
        many.append(']');
        assertThrows(IllegalArgumentException.class, () -> parse(many.toString()));
    }

    @Test
    void 未知字段忽略且大小写归一() {
        List<TodoStore.TodoItem> items = parse(
                "[{\"content\":\"a\",\"id\":\"x\",\"status\":\"PENDING\",\"priority\":\"HIGH\"}]");
        assertEquals(1, items.size());
        assertEquals("pending", items.get(0).status());
        assertEquals("high", items.get(0).priority());
    }

    @Test
    void 回执渲染含序号状态与优先级() {
        String out = TodoTools.render(List.of(
                new TodoStore.TodoItem("第一步", "completed", null),
                new TodoStore.TodoItem("第二步", "in_progress", "high")));
        assertTrue(out.contains("共 2 项"));
        assertTrue(out.contains("1. [completed] 第一步"));
        assertTrue(out.contains("2. [in_progress] 第二步（优先级:high）"));

        assertEquals("任务清单已清空。", TodoTools.render(List.of()));
    }

    @Test
    void 注入段渲染与回执同格式空清单零注入() {
        // P0-1：promptSection 是 AssistantRegistry 每轮注入 system 的清单段
        String out = TodoTools.promptSection(List.of(
                new TodoStore.TodoItem("第一步", "completed", null),
                new TodoStore.TodoItem("第二步", "in_progress", "high")));
        assertTrue(out.startsWith("【当前任务清单"));
        assertTrue(out.contains("1. [completed] 第一步"));
        assertTrue(out.contains("2. [in_progress] 第二步（优先级:high）"));
        // 空清单返回空串——闲聊会话零噪音
        assertEquals("", TodoTools.promptSection(List.of()));
    }

    @Test
    void 落库清单可读回且跨会话隔离() throws Exception {
        // P0-1 链路级：todo_write 全量替换 → currentTodos 读回（AssistantRegistry 注入的数据源）
        var tempDir = java.nio.file.Files.createTempDirectory("todo-readback");
        try {
            var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(
                    new org.sqlite.JDBC(), "jdbc:sqlite:" + tempDir.resolve("t.db"));
            var jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
            top.dddpeter.himate.db.DbConfig.initSchema(jdbc);
            var store = new TodoStore(jdbc, new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
            TodoTools tools = new TodoTools(store, json);

            tools.todoWrite("[{\"content\":\"任务甲\",\"status\":\"in_progress\",\"priority\":\"high\"}]", "s1");
            tools.todoWrite("[{\"content\":\"别会话的\"}]", "s2");

            List<TodoStore.TodoItem> back = tools.currentTodos("s1");
            assertEquals(1, back.size(), "读回一条");
            assertEquals("任务甲", back.get(0).content());
            assertEquals("in_progress", back.get(0).status());
            assertEquals("high", back.get(0).priority());
            assertTrue(tools.currentTodos("s2").size() == 1
                    && "别会话的".equals(tools.currentTodos("s2").get(0).content()), "会话隔离");
            assertTrue(tools.currentTodos(null).isEmpty(), "null 会话安全");
            assertTrue(TodoTools.promptSection(back).contains("[in_progress] 任务甲"), "读回数据可直接渲染注入段");
        } finally {
            deleteRecursively(tempDir);
        }
    }

    /** Task 走清单语义（带 todos）时转发到 todoWrite：落库与回执必须与 todoWrite 完全一致。 */
    @Test
    void Task别名转发到todoWrite() throws Exception {
        java.nio.file.Path tempDir = java.nio.file.Files.createTempDirectory("todo-alias-test");
        try {
            var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(
                    new org.sqlite.JDBC(), "jdbc:sqlite:" + tempDir.resolve("t.db"));
            var jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
            top.dddpeter.himate.db.DbConfig.initSchema(jdbc);
            var store = new TodoStore(jdbc, new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
            TodoTools tools = new TodoTools(store, json);

            String receipt = tools.routeTask("[{\"content\":\"别名任务\",\"status\":\"in_progress\"}]",
                    null, null, null, null, "s1");
            assertTrue(receipt.contains("别名任务"), "回执含清单内容：" + receipt);

            List<TodoStore.TodoItem> back = tools.currentTodos("s1");
            assertEquals(1, back.size(), "别名写入同样落库");
            assertEquals("别名任务", back.get(0).content());
            assertEquals("in_progress", back.get(0).status());
        } finally {
            deleteRecursively(tempDir);
        }
    }

    // ==================== Task 双语义分流（2026-12-25） ====================

    /**
     * 模型把 Task 当 Claude Code 的派生子代理调（传 description/prompt/query + subagent_type）——
     * 实锤事故形态：落进「todos 必须是 JSON 数组字符串」，整轮白跑。
     * 无 scout 能力时（单测环境无 ScoutService Bean）应回降级提示语，不炸回合、不动清单。
     */
    @Test
    void Task走子代理语义不误伤清单() {
        TodoTools tools = new TodoTools(null, json);
        String out = tools.routeTask(null, "复核 DiagramBlock 与测试现状",
                "只做代码研究不改代码", null, null, "s1");
        assertTrue(out.contains("侦察"), "应转入侦察语义：" + out);
        assertTrue(out.contains("todoWrite"), "应给出清单工具的替代指引：" + out);
    }

    /** 两类参数皆无：回用法提示，不抛异常。 */
    @Test
    void Task无参回用法提示() {
        TodoTools tools = new TodoTools(null, json);
        String out = tools.routeTask(null, null, null, null, null, "s1");
        assertTrue(out.contains("todos"), "提示应点明两种入参形态：" + out);
    }

    /** todos 与 description 同时给：清单语义优先（todos 非空即走清单），不派生侦察。 */
    @Test
    void Task清单语义优先于侦察语义() throws Exception {
        java.nio.file.Path tempDir = java.nio.file.Files.createTempDirectory("todo-alias-priority");
        try {
            var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(
                    new org.sqlite.JDBC(), "jdbc:sqlite:" + tempDir.resolve("t.db"));
            var jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
            top.dddpeter.himate.db.DbConfig.initSchema(jdbc);
            var store = new TodoStore(jdbc, new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
            TodoTools tools = new TodoTools(store, json);

            String out = tools.routeTask("[{\"content\":\"优先清单\"}]",
                    "同时带了侦察描述", null, null, null, "s1");
            assertTrue(out.contains("优先清单"), "todos 非空时走清单语义：" + out);
            assertEquals(1, tools.currentTodos("s1").size());
        } finally {
            deleteRecursively(tempDir);
        }
    }

    /**
     * 可写档（general-purpose）在无子代理能力时应给出降级提示，不炸回合、不动清单。
     * 提示语须点明可写档与 todoWrite 两个出口。
     */
    @Test
    void Task可写档无能力时降级不炸回合() {
        TodoTools tools = new TodoTools(null, json);
        String out = tools.routeTask(null, "把 Foo.java 改成新实现并跑测试",
                null, null, null, "general-purpose", "s1");
        assertTrue(out.contains("todoWrite"), "应给出清单工具的替代指引：" + out);
        assertTrue(out.contains("未执行"), "应明确未执行：" + out);
    }

    /** 未知 subagent_type 不得被当成可写档——默认最保守（猜错时给只读能力）。 */
    @Test
    void Task未知档位不误判为可写档() {
        assertAll(
                () -> assertFalse(TodoTools.isWritableTier("Explore")),
                () -> assertFalse(TodoTools.isWritableTier("explore")),
                () -> assertFalse(TodoTools.isWritableTier("Plan")),
                () -> assertFalse(TodoTools.isWritableTier(null)),
                () -> assertFalse(TodoTools.isWritableTier("")),
                () -> assertFalse(TodoTools.isWritableTier("   ")),
                () -> assertFalse(TodoTools.isWritableTier("随便")),
                () -> assertTrue(TodoTools.isWritableTier("general-purpose")),
                () -> assertTrue(TodoTools.isWritableTier("general_purpose")),
                () -> assertTrue(TodoTools.isWritableTier("generalPurpose")),
                () -> assertTrue(TodoTools.isWritableTier("worker")),
                () -> assertTrue(TodoTools.isWritableTier("GENERAL-PURPOSE")));
    }

    /** 带 subagent_type 的分流：todos 非空时仍然优先走清单语义，不因档位而改道。 */
    @Test
    void Task清单语义优先于可写档() throws Exception {
        java.nio.file.Path tempDir = java.nio.file.Files.createTempDirectory("todo-alias-writable");
        try {
            var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(
                    new org.sqlite.JDBC(), "jdbc:sqlite:" + tempDir.resolve("t.db"));
            var jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
            top.dddpeter.himate.db.DbConfig.initSchema(jdbc);
            var store = new TodoStore(jdbc, new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
            TodoTools tools = new TodoTools(store, json);

            String out = tools.routeTask("[{\"content\":\"优先清单\"}]",
                    "同时带了执行描述", null, null, null, "general-purpose", "s1");
            assertTrue(out.contains("优先清单"), "todos 非空时走清单语义：" + out);
            assertEquals(1, tools.currentTodos("s1").size());
        } finally {
            deleteRecursively(tempDir);
        }
    }

    private static void deleteRecursively(java.nio.file.Path dir) throws Exception {
        try (var walk = java.nio.file.Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    java.nio.file.Files.delete(p);
                } catch (Exception ignored) {
                    // 测试清理失败不影响结果
                }
            });
        }
    }
}
