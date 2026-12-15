package top.dddpeter.himate.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 会话任务清单持久化（todo_write 全量替换语义，表结构见 DbConfig todos）。
 * 纯 CRUD；清单 JSON 解析与校验在 {@code tools.TodoTools}。
 */
@Component
public class TodoStore {

    private static final Logger log = LoggerFactory.getLogger(TodoStore.class);

    /**
     * 一条任务。
     *
     * @param content  任务内容，非空
     * @param status   pending / in_progress / completed
     * @param priority high / medium / low，可空
     */
    public record TodoItem(String content, String status, String priority) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public TodoStore(JdbcTemplate appJdbcTemplate,
                     PlatformTransactionManager txManager) {
        this.jdbc = appJdbcTemplate;
        this.tx = new TransactionTemplate(txManager);
    }

    /** 全量替换某会话的清单：单事务内先清后插，seq 重排 1..n；中途死掉不落半截清单。items 为空即清空。 */
    public void replace(String sessionId, List<TodoItem> items) {
        long now = System.currentTimeMillis();
        tx.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM todos WHERE session_id = ?", sessionId);
            // 逐条插入而非 batchUpdate：Spring 6.2 起 ParameterizedPreparedStatementSetter 去掉了
            // 索引参数，seq 重排需要下标；本地 SQLite 单连接、条数≤上限 100，循环开销可忽略
            for (int i = 0; i < items.size(); i++) {
                TodoItem it = items.get(i);
                jdbc.update(
                        "INSERT INTO todos(session_id, seq, content, status, priority, updated_at)"
                                + " VALUES (?,?,?,?,?,?)",
                        sessionId, i + 1, it.content(), it.status(), it.priority(), now);
            }
        });
    }

    /** 按展示顺序读取某会话的清单；无清单返回空列表。 */
    public List<TodoItem> find(String sessionId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT content, status, priority FROM todos WHERE session_id = ? ORDER BY seq", sessionId);
        List<TodoItem> items = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            items.add(new TodoItem(
                    String.valueOf(r.get("content")),
                    String.valueOf(r.get("status")),
                    r.get("priority") == null ? null : String.valueOf(r.get("priority"))));
        }
        return items;
    }

    /** 删除会话时级联清清单（HiMateService.deleteSession 调用）。 */
    public int deleteBySession(String sessionId) {
        return jdbc.update("DELETE FROM todos WHERE session_id = ?", sessionId);
    }
}
