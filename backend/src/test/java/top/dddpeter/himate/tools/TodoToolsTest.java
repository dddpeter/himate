package top.dddpeter.himate.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import top.dddpeter.himate.db.TodoStore;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
    void 多条in_progress拒绝() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> parse("""
                [{"content":"a","status":"in_progress"},{"content":"b","status":"in_progress"}]"""));
        assertTrue(e.getMessage().contains("in_progress"), "错误信息指明原因");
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

    /** Task 是 todoWrite 的别名薄壳：转发后落库与回执必须与 todoWrite 完全一致。 */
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

            String receipt = tools.taskAlias("[{\"content\":\"别名任务\",\"status\":\"in_progress\"}]", "s1");
            assertTrue(receipt.contains("别名任务"), "回执含清单内容：" + receipt);

            List<TodoStore.TodoItem> back = tools.currentTodos("s1");
            assertEquals(1, back.size(), "别名写入同样落库");
            assertEquals("别名任务", back.get(0).content());
            assertEquals("in_progress", back.get(0).status());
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
