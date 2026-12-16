package top.dddpeter.himate.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLAN-TASK-RAIL 批次语义单测：id 稳定性、content 兜底、封批判定、
 * removed 标记、状态回退重计时、批次分组排序、历史遗留兼容。
 */
class TodoStoreBatchTest {

    @TempDir
    Path tempDir;

    private TodoStore newStore() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new TodoStore(jdbc, new DataSourceTransactionManager(ds));
    }

    /** 快捷构造：无 id 的全新任务（模型首写形态）。 */
    private static TodoStore.TodoItem item(String content, String status, String priority) {
        return new TodoStore.TodoItem(content, status, priority, null, null, null, null, null, null);
    }

    @Test
    void 同id任务继承身份与计时() {
        TodoStore store = newStore();
        store.replace("s1", List.of(item("任务甲", "in_progress", "high")));
        List<TodoStore.TodoItem> first = store.find("s1");
        assertEquals(1, first.size());
        String id = first.get(0).id();
        assertNotNull(id, "首写生成稳定 id");
        Long startedAt = first.get(0).startedAt();
        assertNotNull(startedAt, "in_progress 打 started_at");

        // 带 id 更新为 completed：身份与 started_at 延续，ended_at 打上
        store.replace("s1", List.of(new TodoStore.TodoItem("任务甲", "completed", "high",
                id, null, null, null, null, null)));
        List<TodoStore.TodoItem> second = store.find("s1");
        assertEquals(id, second.get(0).id(), "同 id 继承身份");
        assertEquals(startedAt, second.get(0).startedAt(), "started_at 延续");
        assertNotNull(second.get(0).endedAt(), "completed 打 ended_at");
    }

    @Test
    void 无id时content兜底继承() {
        TodoStore store = newStore();
        store.replace("s1", List.of(item("写文档", "in_progress", null)));
        String id = store.find("s1").get(0).id();
        Long startedAt = store.find("s1").get(0).startedAt();

        // 模型丢 id，仅 content 相同：仍继承（防断链）
        store.replace("s1", List.of(item("写文档", "completed", null)));
        List<TodoStore.TodoItem> after = store.find("s1");
        assertEquals(id, after.get(0).id(), "content 兜底命中继承");
        assertEquals(startedAt, after.get(0).startedAt(), "计时延续");
    }

    @Test
    void 未完成任务全部剔除触发封批() {
        TodoStore store = newStore();
        store.replace("s1", List.of(
                item("旧任务一", "in_progress", "high"),
                item("旧任务二", "pending", null)));
        String oldBatchId = store.find("s1").get(0).batchId();
        assertNotNull(oldBatchId);

        // 新清单不含任何旧未完成任务 → 封批 + 新批
        store.replace("s1", List.of(item("全新任务", "pending", null)));
        List<TodoStore.TodoBatch> batches = store.findBatches("s1");
        assertEquals(2, batches.size(), "封批后两个批次");
        // 当前批在前
        assertNull(batches.get(0).closedAt(), "第一个批次是当前批");
        assertEquals(1, batches.get(0).items().size());
        assertEquals("全新任务", batches.get(0).items().get(0).content());
        // 旧批冻结只读
        assertNotNull(batches.get(1).closedAt(), "旧批已封");
        assertEquals(2, batches.get(1).items().size());
        assertTrue(batches.get(1).items().stream().allMatch(it -> it.closedAt() != null),
                "旧批条目 closed_at 一致");
        // 未完成条目标 removed
        assertTrue(batches.get(1).items().stream()
                        .allMatch(it -> it.removedAt() != null),
                "旧批未完成任务随批标 removed");
        // 新批不复用旧批号
        var newBatchId = batches.get(0).batchId();
        assertNotNull(newBatchId);
        assertTrue(!newBatchId.equals(oldBatchId), "新批换新批号");
    }

    @Test
    void 继承修订不封批() {
        TodoStore store = newStore();
        store.replace("s1", List.of(item("进行中", "in_progress", null)));
        String id = store.find("s1").get(0).id();
        String oldBatchId = store.find("s1").get(0).batchId();

        // 未完成任务被继承（修订语义）：不封批
        store.replace("s1", List.of(new TodoStore.TodoItem("进行中", "completed", null,
                id, null, null, null, null, null)));
        List<TodoStore.TodoBatch> batches = store.findBatches("s1");
        assertEquals(1, batches.size(), "不封批，仍单批");
        assertNull(batches.get(0).closedAt());
        assertEquals(oldBatchId, batches.get(0).batchId(), "批号沿用");
    }

    @Test
    void completed旧任务被剔除不封批也不标removed() {
        TodoStore store = newStore();
        store.replace("s1", List.of(
                item("已完成", "completed", null),
                item("进行中", "in_progress", null)));
        String progressId = store.find("s1").stream()
                .filter(it -> "进行中".equals(it.content())).findFirst().orElseThrow().id();

        // 清理已完成任务 + 修订进行中：批不封
        store.replace("s1", List.of(new TodoStore.TodoItem("进行中", "completed", null,
                progressId, null, null, null, null, null)));
        List<TodoStore.TodoBatch> batches = store.findBatches("s1");
        assertEquals(1, batches.size(), "清理已完成不封批");
        assertEquals(1, batches.get(0).items().size());
    }

    @Test
    void 状态回退清时间戳重计时() {
        TodoStore store = newStore();
        store.replace("s1", List.of(item("任务甲", "completed", null)));
        String id = store.find("s1").get(0).id();
        Long endedAt = store.find("s1").get(0).endedAt();
        assertNotNull(endedAt);

        // completed → in_progress：ended_at 清空，started_at 延续（不重开计时）
        store.replace("s1", List.of(new TodoStore.TodoItem("任务甲", "in_progress", null,
                id, null, null, null, null, null)));
        List<TodoStore.TodoItem> after = store.find("s1");
        assertNull(after.get(0).endedAt(), "回退清 ended_at");
        assertNotNull(after.get(0).startedAt(), "started_at 延续");
    }

    @Test
    void 批次按closedAt倒序当前批恒在前() {
        TodoStore store = newStore();
        // 批1：未完成任务 → 封批
        store.replace("s1", List.of(item("批一任务", "pending", null)));
        store.replace("s1", List.of(item("批二任务", "pending", null)));
        // 批2：全部完成后全量替换 → 封批
        String id = store.findBatches("s1").get(0).items().get(0).id();
        store.replace("s1", List.of(new TodoStore.TodoItem("批二任务", "completed", null,
                id, null, null, null, null, null)));
        store.replace("s1", List.of(item("批三任务", "pending", null)));

        List<TodoStore.TodoBatch> batches = store.findBatches("s1");
        assertEquals(3, batches.size());
        assertNull(batches.get(0).closedAt(), "当前批在前");
        assertEquals("批三任务", batches.get(0).items().get(0).content());
        // 批2（最近封）在批1 之前
        assertNotNull(batches.get(1).closedAt());
        assertNotNull(batches.get(2).closedAt());
        assertTrue(batches.get(1).closedAt() >= batches.get(2).closedAt(), "封批时间倒序");
        assertEquals("批二任务", batches.get(1).items().get(0).content());
        assertEquals("批一任务", batches.get(2).items().get(0).content());
    }

    @Test
    void 空数组封批当前无批时不误建新批() {
        TodoStore store = newStore();
        store.replace("s1", List.of(item("任务", "completed", null)));
        // 全部完成后传 []：旧批无未完成 → 不封批（直接删当前批行），无遗留批次
        store.replace("s1", List.of());
        List<TodoStore.TodoBatch> batches = store.findBatches("s1");
        assertTrue(batches.isEmpty(), "清空后无批次");
        assertTrue(store.find("s1").isEmpty());
    }

    @Test
    void 历史遗留无批号数据兼容读出() {
        TodoStore store = newStore();
        // 直接 INSERT 模拟旧版数据（无 batch_id/id/时间列）
        store.replace("s1", List.of(item("新写任务", "pending", null)));
        store.jdbcForTest().update(
                "UPDATE todos SET batch_id = NULL, id = NULL, started_at = NULL,"
                        + " ended_at = NULL, closed_at = NULL WHERE session_id = 's1'");

        List<TodoStore.TodoBatch> batches = store.findBatches("s1");
        assertEquals(1, batches.size(), "遗留数据整体一个批次");
        assertNull(batches.get(0).batchId());
        assertEquals("新写任务", batches.get(0).items().get(0).content());
        assertNull(batches.get(0).items().get(0).id());
    }

    @Test
    void seq会话内全局递增跨批不撞主键() {
        TodoStore store = newStore();
        store.replace("s1", List.of(item("旧", "pending", null)));
        store.replace("s1", List.of(item("新", "pending", null))); // 封批，旧批保留
        // 新批 seq 必须从旧批 max+1 起，否则 (session_id, seq) 主键冲突
        List<TodoStore.TodoBatch> batches = store.findBatches("s1");
        assertEquals(2, batches.size(), "两批共存说明主键未撞（撞了会抛异常）");
        assertTrue(store.seqOf(batches.get(0).items().get(0)) > store.seqOf(batches.get(1).items().get(0)),
                "新批 seq 大于旧批");
    }
}
