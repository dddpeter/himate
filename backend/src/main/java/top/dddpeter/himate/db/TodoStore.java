package top.dddpeter.himate.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话任务清单持久化（todo_write 全量替换语义，表结构见 DbConfig todos）。
 * 纯 CRUD；清单 JSON 解析与校验在 {@code tools.TodoTools}。
 * PLAN-TASK-RAIL：批次化——全量替换只作用于当前批（closed_at IS NULL 的行），
 * 旧批封批只读保留；任务 id 跨批次稳定，用于继承与前端 key。
 */
@Component
public class TodoStore {

    private static final Logger log = LoggerFactory.getLogger(TodoStore.class);

    private static final String COLS =
            "content, status, priority, batch_id, id, started_at, ended_at, removed_at, closed_at";

    /**
     * 一条任务。
     *
     * @param content   任务内容，非空
     * @param status    pending / in_progress / completed
     * @param priority  high / medium / low，可空
     * @param id        稳定任务 id（UUID，跨 todo_write 继承；历史遗留数据可空）
     * @param batchId   批次号（UUID；历史遗留数据可空）
     * @param startedAt 首次 in_progress 时刻，可空
     * @param endedAt   首次 completed 时刻，可空
     * @param removedAt 未完成即被后续清单剔除的时刻，可空
     * @param closedAt  批次封闭时刻（冗余存行上，批内一致），可空
     */
    public record TodoItem(String content, String status, String priority,
                           String id, String batchId, Long startedAt, Long endedAt,
                           Long removedAt, Long closedAt) {
        /** 兼容旧三参构造（解析入口/既有测试用）：批次与时间字段置空，由 store 落库时补齐。 */
        public TodoItem(String content, String status, String priority) {
            this(content, status, priority, null, null, null, null, null, null);
        }
    }

    /**
     * 一个批次：同批任务集合 + 封闭时刻。当前批 closedAt 为 null。
     */
    public record TodoBatch(String batchId, Long closedAt, List<TodoItem> items) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public TodoStore(JdbcTemplate appJdbcTemplate,
                     PlatformTransactionManager txManager) {
        this.jdbc = appJdbcTemplate;
        this.tx = new TransactionTemplate(txManager);
    }

    /**
     * 全量替换当前批的清单（PLAN-TASK-RAIL 批次语义）：
     * 单事务内完成——① 读取当前批旧条目；② 继承判定（id 匹配优先，content 兜底）；
     * ③ 封批判定（旧批未完成条目无一条被继承 → 封批 + 剔除的未完成任务标 removed）；
     * ④ 删当前批旧行、按继承结果写新行（seq 会话内全局递增）。中途死掉不落半截。
     * items 为空且旧批无未完成条目 → 封批（清单清空的口径）。
     */
    public void replace(String sessionId, List<TodoItem> items) {
        long now = System.currentTimeMillis();
        tx.executeWithoutResult(txStatus -> {
            List<TodoItem> current = queryCurrent(sessionId);
            // 继承判定：返回行序 = 传入 items 序，每项标记继承源（null = 新任务）
            List<TodoItem> resolved = resolveInheritance(sessionId, current, items);
            // 封批判定（PLAN-TASK-RAIL）：当前批非空且新清单未继承任何条目 → 封批。
            // resolved 的 id 非空 ⟺ 该条目继承自当前批。三种封批入口：
            // ① 非空新清单另起炉灶（含全部完成后新开一批）→ 旧批归档；
            // ② [] 清单但旧批仍有未完成 → 冻结归档；③ [] 且旧批全完成 → 不封批直接清空（无冻结价值）
            boolean hasUnfinished = current.stream()
                    .anyMatch(it -> !"completed".equals(it.status()) && it.removedAt() == null);
            boolean noInheritance = resolved.stream().noneMatch(r -> r.id() != null);
            boolean closeBatch = !current.isEmpty() && noInheritance
                    && (hasUnfinished || !items.isEmpty());
            String currentBatchId = current.isEmpty() ? null : current.get(0).batchId();
            if (closeBatch && currentBatchId != null) {
                // 遗留数据（batch_id NULL）不属任何批：封批/删除都不得触碰（plan 冻结口径）
                jdbc.update("UPDATE todos SET closed_at = ? WHERE session_id = ? AND closed_at IS NULL"
                        + " AND batch_id IS NOT NULL", now, sessionId);
                jdbc.update("UPDATE todos SET removed_at = ? WHERE session_id = ? AND closed_at IS NOT NULL"
                                + " AND removed_at IS NULL AND status != 'completed'",
                        now, sessionId);
                currentBatchId = null; // 新批
            }
            // 删当前批旧行（已封批的行与遗留数据不动），写新行
            jdbc.update("DELETE FROM todos WHERE session_id = ? AND closed_at IS NULL"
                    + " AND batch_id IS NOT NULL", sessionId);
            long seq = nextSeq(sessionId);
            // 批号统一取 activeBatch：未封批时 = 旧批号（继承条目批号不变）；
            // 封批时 = 新批号（继承条目身份/计时延续，但整批归入新工作流，防幽灵批）
            String activeBatch = currentBatchId != null ? currentBatchId : newBatchId();
            for (TodoItem it : resolved) {
                String itemId = it.id() != null ? it.id() : newId();
                Long startedAt = it.startedAt();
                Long endedAt = it.endedAt();
                if ("in_progress".equals(it.status()) && startedAt == null) {
                    startedAt = now;
                }
                if ("completed".equals(it.status()) && endedAt == null) {
                    endedAt = now;
                }
                // 状态回退（completed → pending/in_progress）：清时间戳重新计时
                if ("pending".equals(it.status()) || "in_progress".equals(it.status())) {
                    endedAt = null;
                }
                jdbc.update(
                        "INSERT INTO todos(session_id, seq, content, status, priority, batch_id, id,"
                                + " started_at, ended_at, closed_at, updated_at)"
                                + " VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                        sessionId, seq++, it.content(), it.status(), it.priority(),
                        activeBatch, itemId, startedAt, endedAt, null, now);
            }
        });
    }

    /**
     * 继承判定：新清单条目按 id 匹配当前批旧条目（同任务），无 id/不中时 content 兜底。
     * 返回行序 = 传入 items 序；被继承条目带旧 id/batchId/startedAt/endedAt，其余为全新任务。
     */
    private List<TodoItem> resolveInheritance(String sessionId, List<TodoItem> current,
                                              List<TodoItem> items) {
        Map<String, TodoItem> byId = new HashMap<>();
        Map<String, TodoItem> byContent = new HashMap<>();
        for (TodoItem it : current) {
            if (it.id() != null) {
                byId.putIfAbsent(it.id(), it);
            }
            byContent.putIfAbsent(it.content(), it);
        }
        List<TodoItem> resolved = new ArrayList<>(items.size());
        for (TodoItem in : items) {
            TodoItem old = in.id() != null ? byId.get(in.id()) : null;
            // id 不中或未带 id：content 兜底（已 completed 的旧条目不认领——模型重建同名新任务）
            if (old == null) {
                TodoItem candidate = byContent.get(in.content());
                if (candidate != null && !"completed".equals(candidate.status())) {
                    old = candidate;
                }
            }
            if (old != null) {
                resolved.add(new TodoItem(in.content(), in.status(), in.priority(),
                        old.id(), old.batchId(), old.startedAt(), old.endedAt(),
                        null, old.closedAt()));
            } else {
                resolved.add(new TodoItem(in.content(), in.status(), in.priority(),
                        null, null, null, null, null, null));
            }
        }
        return resolved;
    }

    /** 读取当前批（未封批）清单，按 seq 排序。遗留数据（batch_id NULL）不属任何批，不可被 replace 触碰。 */
    private List<TodoItem> queryCurrent(String sessionId) {
        return queryWhere(sessionId, "batch_id IS NOT NULL AND closed_at IS NULL");
    }

    /**
     * 按批次分组读取某会话全部清单：当前批在前，已封批按 closed_at 倒序；无清单返回空列表。
     * 历史遗留数据（batch_id 为 NULL）整体视为一个不可更新批（closed_at 置 0 排最后）。
     */
    public List<TodoBatch> findBatches(String sessionId) {
        List<TodoItem> rows = queryWhere(sessionId, "1=1");
        List<TodoItem> legacy = new ArrayList<>();
        List<TodoItem> current = new ArrayList<>();
        List<List<TodoItem>> closed = new ArrayList<>();
        Map<String, List<TodoItem>> byBatch = new HashMap<>();
        for (TodoItem it : rows) {
            if (it.batchId() == null) {
                legacy.add(it);
                continue;
            }
            if (it.closedAt() != null) {
                byBatch.computeIfAbsent(it.batchId(), k -> new ArrayList<>()).add(it);
            } else {
                current.add(it);
            }
        }
        for (List<TodoItem> batchItems : byBatch.values()) {
            closed.add(batchItems);
        }
        // 已封批按 closed_at 倒序（最近封的在前）
        closed.sort((a, b) -> Long.compare(b.get(0).closedAt(), a.get(0).closedAt()));
        List<TodoBatch> result = new ArrayList<>();
        if (!current.isEmpty()) {
            result.add(new TodoBatch(current.get(0).batchId(), null, current));
        }
        for (List<TodoItem> batchItems : closed) {
            result.add(new TodoBatch(batchItems.get(0).batchId(), batchItems.get(0).closedAt(), batchItems));
        }
        if (!legacy.isEmpty()) {
            result.add(new TodoBatch(null, 0L, legacy));
        }
        return result;
    }

    /**
     * @deprecated 使用 {@link #findBatches(String)}（批次化后单列表已不表达完整状态）
     */
    @Deprecated
    public List<TodoItem> find(String sessionId) {
        return queryWhere(sessionId, "1=1");
    }

    /** 删除会话时级联清清单（HiMateService.deleteSession 调用）。 */
    public int deleteBySession(String sessionId) {
        return jdbc.update("DELETE FROM todos WHERE session_id = ?", sessionId);
    }

    // ---------- 内部 ----------

    /** 供测试直查遗留数据（不对外暴露写能力）。 */
    JdbcTemplate jdbcForTest() {
        return jdbc;
    }

    private List<TodoItem> queryWhere(String sessionId, String whereClause) {
        String sql = "SELECT " + COLS + " FROM todos WHERE session_id = ? AND " + whereClause
                + " ORDER BY seq";
        List<Map<String, Object>> rows = jdbc.queryForList(sql, sessionId);
        List<TodoItem> items = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            items.add(new TodoItem(
                    String.valueOf(r.get("content")),
                    String.valueOf(r.get("status")),
                    r.get("priority") == null ? null : String.valueOf(r.get("priority")),
                    r.get("id") == null ? null : String.valueOf(r.get("id")),
                    r.get("batch_id") == null ? null : String.valueOf(r.get("batch_id")),
                    toLong(r.get("started_at")),
                    toLong(r.get("ended_at")),
                    toLong(r.get("removed_at")),
                    toLong(r.get("closed_at"))));
        }
    return items;
    }

    private static Long toLong(Object v) {
        return v == null ? null : ((Number) v).longValue();
    }

    /** seq 随行读出（测试断言跨批主键用；id 全局唯一，展示排序在 SQL 层完成）。 */
    public long seqOf(TodoItem it) {
        if (it == null || it.id() == null) {
            return 0;
        }
        Integer seq = jdbc.queryForObject(
                "SELECT seq FROM todos WHERE id = ?", Integer.class, it.id());
        return seq == null ? 0 : seq;
    }

    private long nextSeq(String sessionId) {
        Integer max = jdbc.queryForObject(
                "SELECT MAX(seq) FROM todos WHERE session_id = ?", Integer.class, sessionId);
        return max == null ? 1 : max + 1;
  }
    private static String newId() {
        return java.util.UUID.randomUUID().toString();
    }

    private static String newBatchId() {
        return java.util.UUID.randomUUID().toString();
    }
}
