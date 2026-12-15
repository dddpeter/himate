package top.dddpeter.himate.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.TodoStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 会话级任务清单工具（吸收自 agentscope-java builtin/TodoTools 的 todo_write，
 * 按本工程 langchain4j + SQLite 体系重写）。
 *
 * <p>单工具 {@code todo_write}，<b>全量替换</b>语义：模型每次传入完整列表，工具整表重建——
 * 模型无需推理增量 id 或 diff，最新完整列表永远是事实源。清单按会话（memoryId）隔离并落
 * SQLite todos 表，跨重启不丢。
 *
 * <p>不设总闸/确认流：纯会话状态，不触碰文件、命令等危险面（对齐 FileTools/ShellTools
 * 的权限模型——只有危险面才需要门）。
 */
@Component
public class TodoTools {

    private static final Logger log = LoggerFactory.getLogger(TodoTools.class);

    private static final int MAX_ITEMS = 100;
    private static final int MAX_CONTENT_LEN = 1000;
    private static final Set<String> STATUSES = Set.of("pending", "in_progress", "completed");
    private static final Set<String> PRIORITIES = Set.of("high", "medium", "low");

    private final TodoStore store;
    private final ObjectMapper json;

    public TodoTools(TodoStore store, ObjectMapper json) {
        this.store = store;
        this.json = json;
    }

    @Tool("创建并维护当前会话的结构化任务清单。每次调用传入【完整的】更新后列表——本工具全量替换、"
            + "不做合并；不再需要的任务直接从列表里省略即可删除。\n"
            + "## 何时使用\n"
            + "- 任务有 3 个以上不同步骤，需要规划和进度跟踪\n"
            + "- 用户一次给出多个任务（编号或并列），或要求列任务清单\n"
            + "- 收到新指令先补进清单；开始做某项前把该项标为 in_progress（同一时刻只能有一条 in_progress）；"
            + "该项真正做完（含必要验证）后才标 completed\n"
            + "## 何时不用\n"
            + "- 单一简单步骤（少于 3 个琐碎步骤）、纯问答/闲聊\n"
            + "## 规则\n"
            + "- 实时更新状态，不要攒到最后批量补\n"
            + "- 只有实际完成（包括验证）才标 completed，绝不凭意图标记\n"
            + "- 被阻塞或部分完成时保持 in_progress，并补一条描述阻塞点的跟进任务\n"
            + "- 内容要具体可执行，大任务拆成小步骤")
    public String todoWrite(
            @P(value = "完整的任务清单 JSON 数组字符串。每项含 content（必填，≤1000字）、"
                    + "status（pending/in_progress/completed，缺省 pending）、"
                    + "priority（high/medium/low，可省略）。传 [] 表示清空清单。",
                name = "todos", required = true) String todosJson,
            @ToolMemoryId Object memoryId) {
        StopCheck.throwIfStopped(memoryId);
        List<TodoStore.TodoItem> items;
        try {
            items = parse(json, todosJson);
        } catch (IllegalArgumentException e) {
            return "参数错误：" + e.getMessage();
        }
        String sessionId = String.valueOf(memoryId);
        try {
            store.replace(sessionId, items);
        } catch (Exception e) {
            log.error("todo_write 落库失败 session={}", sessionId, e);
            return "任务清单保存失败：" + e.getMessage();
        }
        return render(items);
    }

    // ==================== 读回与注入（PLAN-DURABLE-IMPROVEMENTS P0-1） ====================

    /**
     * 读回当前会话的任务清单（落库原样）。memoryId 即 sessionId；读失败（旁路容错）
     * 返回空列表——注入链路拿到空清单零注入，闲聊会话零噪音。
     */
    public List<TodoStore.TodoItem> currentTodos(Object memoryId) {
        if (memoryId == null) {
            return List.of();
        }
        try {
            return store.find(String.valueOf(memoryId));
        } catch (Exception e) {
            log.warn("任务清单读回失败（注入跳过）: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 注入段渲染：与 {@link #render} 工具回执同格式（模型看到同一副面孔），
     * 空清单返回空串（调用方据此零注入）。public 供 AssistantRegistry 跨包调用。
     */
    public static String promptSection(List<TodoStore.TodoItem> items) {
        if (items == null || items.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("【当前任务清单（todo_write 落库）】共 ")
                .append(items.size()).append(" 项，随进度用 todo_write 更新：\n");
        for (int i = 0; i < items.size(); i++) {
            TodoStore.TodoItem it = items.get(i);
            sb.append(i + 1).append(". [").append(it.status()).append("] ").append(it.content());
            if (it.priority() != null) {
                sb.append("（优先级:").append(it.priority()).append('）');
            }
            sb.append('\n');
        }
        return sb.toString().strip();
    }

    // ==================== 解析与渲染（纯函数，便于单测） ====================

    /**
     * 解析并校验模型传入的清单 JSON。全量替换语义下整体合法才接受：任何一项非法即整次拒绝，
     * 返回的错误信息带项序号，模型可据此自纠。
     *
     * <p>未知字段忽略；缺失 status 视为 pending；缺失 priority 视为无优先级。
     *
     * @throws IllegalArgumentException JSON 不合法 / 缺 content / status 或 priority 取值非法
     *                                  / 条数或单条内容超限 / in_progress 多于一条
     */
    static List<TodoStore.TodoItem> parse(ObjectMapper mapper, String todosJson) {
        if (todosJson == null || todosJson.isBlank()) {
            throw new IllegalArgumentException(
                    "todos 必须是 JSON 数组字符串，例如 [{\"content\":\"第一步\",\"status\":\"pending\"}]");
        }
        List<Map<String, Object>> raw;
        try {
            raw = mapper.readValue(todosJson, new TypeReference<>() {});
        } catch (Exception e) {
            throw new IllegalArgumentException("todos 不是合法的 JSON 数组：" + e.getMessage());
        }
        if (raw.size() > MAX_ITEMS) {
            throw new IllegalArgumentException(
                    "任务数超过上限 " + MAX_ITEMS + "（当前 " + raw.size() + "），请拆分或合并条目");
        }
        List<TodoStore.TodoItem> items = new ArrayList<>(raw.size());
        int inProgress = 0;
        for (int i = 0; i < raw.size(); i++) {
            Map<String, Object> row = raw.get(i);
            if (row == null) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 项为 null");
            }
            String content = str(row.get("content"));
            if (content == null || content.isBlank()) {
                throw new IllegalArgumentException("第 " + (i + 1) + " 项缺少非空的 content 字段");
            }
            content = content.strip();
            if (content.length() > MAX_CONTENT_LEN) {
                throw new IllegalArgumentException(
                        "第 " + (i + 1) + " 项 content 超过 " + MAX_CONTENT_LEN + " 字，请拆分该任务");
            }
            String status = str(row.get("status"));
            if (status == null || status.isBlank()) {
                status = "pending";
            } else {
                status = status.strip().toLowerCase(Locale.ROOT);
                if (!STATUSES.contains(status)) {
                    throw new IllegalArgumentException("第 " + (i + 1) + " 项 status 只能是"
                            + " pending/in_progress/completed，收到：" + status);
                }
            }
            if ("in_progress".equals(status)) {
                inProgress++;
            }
            String priority = str(row.get("priority"));
            if (priority != null && !priority.isBlank()) {
                priority = priority.strip().toLowerCase(Locale.ROOT);
                if (!PRIORITIES.contains(priority)) {
                    throw new IllegalArgumentException("第 " + (i + 1) + " 项 priority 只能是"
                            + " high/medium/low，收到：" + priority);
                }
            } else {
                priority = null;
            }
            items.add(new TodoStore.TodoItem(content, status, priority));
        }
        if (inProgress > 1) {
            throw new IllegalArgumentException(
                    "同一时刻只能有一条 in_progress（当前 " + inProgress + " 条），请把其余改为 pending");
        }
        return items;
    }

    /** 渲染写入回执：确认 + 完整清单，让模型能核对写入结果。 */
    static String render(List<TodoStore.TodoItem> items) {
        if (items.isEmpty()) {
            return "任务清单已清空。";
        }
        StringBuilder sb = new StringBuilder("任务清单已更新，共 ")
                .append(items.size()).append(" 项：\n");
        for (int i = 0; i < items.size(); i++) {
            TodoStore.TodoItem it = items.get(i);
            sb.append(i + 1).append(". [").append(it.status()).append("] ").append(it.content());
            if (it.priority() != null) {
                sb.append("（优先级:").append(it.priority()).append('）');
            }
            sb.append('\n');
        }
        return sb.toString().strip();
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }
}
