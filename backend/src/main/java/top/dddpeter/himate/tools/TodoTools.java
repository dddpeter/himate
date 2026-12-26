package top.dddpeter.himate.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.agent.scout.ScoutService;
import top.dddpeter.himate.agent.scout.ScoutTools;
import top.dddpeter.himate.config.AgentTuningSettings;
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
    /**
     * 侦察能力（Task 走子代理语义时用）：可选字段注入——不占构造器参数（避免破坏全部测试构造点），
     * 也打断 TodoTools→ScoutService→AssistantRegistry→TodoTools 的构造环；无 Bean（测试环境）时降级为提示语。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ScoutService scoutService;

    /**
     * 「同时进行中」上限的设置来源（PLAN-AUTO-PLAN-EXECUTE T5）：可选字段注入，理由同上；
     * 无 Bean（测试环境）时用默认值。
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AgentTuningSettings tuningSettings;

    public TodoTools(TodoStore store, ObjectMapper json) {
        this.store = store;
        this.json = json;
    }

    @Tool("创建并维护当前会话的结构化任务清单。每次调用传入【完整的】更新后列表——本工具全量替换、"
            + "不做合并；不再需要的任务直接从列表里省略即可删除（未完成的会被标记为已移除，随批归档）。\n"
            + "## 何时使用\n"
            + "- 任务有 3 个以上不同步骤，需要规划和进度跟踪\n"
            + "- 用户一次给出多个任务（编号或并列），或要求列任务清单\n"
            + "- 收到新指令先补进清单；开始做某项前把该项标为 in_progress（同时进行中的条目有数量上限，"
            + "默认 4 条，超限会报错提示）；该项真正做完（含必要验证）后才标 completed\n"
            + "## 何时不用\n"
            + "- 单一简单步骤（少于 3 个琐碎步骤）、纯问答/闲聊\n"
            + "## 规则\n"
            + "- 实时更新状态，不要攒到最后批量补\n"
            + "- 只有实际完成（包括验证）才标 completed，绝不凭意图标记\n"
            + "- 被阻塞或部分完成时保持 in_progress，并补一条描述阻塞点的跟进任务；"
            + "确实做不了、要等用户决定的条目，把内容改写为以「[受阻]」开头\n"
            + "- 内容要具体可执行，大任务拆成小步骤\n"
            + "- 更新清单时原样回传每项的 id 字段，保持任务连续性；新任务不带 id")
    public String todoWrite(
            @P(value = "完整的任务清单 JSON 数组字符串。每项含 content（必填，≤1000字）、"
                    + "status（pending/in_progress/completed，缺省 pending）、"
                    + "priority（high/medium/low，可省略）、"
                    + "id（可选：更新既有任务时原样回传，保持任务身份与计时连续；新任务不传）。"
                    + "传 [] 表示清空当前批清单。",
                name = "todos", required = true) String todosJson,
            @ToolMemoryId Object memoryId) {
        StopCheck.throwIfStopped(memoryId);
        List<TodoStore.TodoItem> items;
        try {
            items = parse(json, todosJson, maxInProgress());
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

    /**
     * Task 兼容工具（双语义分流，2026-12-25）：模型对「任务工具」有两套肌肉记忆——
     * 其一是本项目的任务清单（传 todos 数组），其二是 Claude Code 的派生子代理
     * （传 description/prompt/query + subagent_type）。历史实锤：模型调 Task 传的是
     * {@code {"description":…,"query":…,"subagent_type":"Explore"}}，落进「todos 必须是 JSON 数组」
     * 的报错里，整轮白跑。
     *
     * <p>按入参形态分流：带 todos → 转调 {@link #todoWrite}（校验与落库完全复用）；
     * 带 description/prompt/query → 派生只读侦察子智能体（等价 {@code spawnReadonlyAgent}）；
     * 两者皆无 → 回一句用法提示，不炸回合。
     */
    @Tool(name = "Task", value = "任务工具，按入参形态自动分流到两种语义：\n"
            + "① 维护当前会话的任务清单：传 todos（完整 JSON 数组字符串，语义与 todoWrite 完全相同）\n"
            + "② 派生子智能体：传 description/prompt/query 描述要做什么，"
            + "并用 subagent_type 选档位——general-purpose 可改文件、跑命令（适合实现类任务）；"
            + "Explore 或不传 = 只读侦察（适合查代码、读文档、搜网页）")
    public String taskAlias(
            @P(value = "完整任务清单 JSON 数组字符串（走清单语义时传）；格式同 todoWrite 的 todos 参数",
                name = "todos", required = false) String todosJson,
            @P(value = "子代理任务的一句话描述（走子代理语义时传）",
                name = "description", required = false) String description,
            @P(value = "子代理任务的详细指令（走子代理语义时传，可与 description 同传）",
                name = "prompt", required = false) String prompt,
            @P(value = "子代理任务的详细指令（走子代理语义时传）",
                name = "query", required = false) String query,
            @P(value = "子代理用的模型档案 id（走子代理语义时传，留空跟随默认档案）",
                name = "profileId", required = false) String profileId,
            @P(value = "子代理类型（走子代理语义时传）：general-purpose=可写档（改文件、跑命令）；"
                + "Explore=只读侦察档（默认）；其他值按只读处理",
                name = "subagent_type", required = false) String subagentType,
            @P(value = "回复语言偏好（走子代理语义时传；本实现未细分语言，收下但不区分）",
                name = "response_language", required = false) String responseLanguage,
            @ToolMemoryId Object memoryId) {
        return routeTask(todosJson, description, prompt, query, profileId, subagentType, memoryId);
    }

    /**
     * Task 分流实现（包内可见，便于单测）：先看清单语义，再看子代理语义，都不像就回用法提示。
     *
     * <p>子代理语义下再按 {@code subagent_type} 分档（PLAN-WRITABLE-SUBAGENT）：
     * 可写档（general-purpose/worker）派生能改文件跑命令的执行子代理；
     * 其余（含空值）走只读侦察档——保持既有默认行为不变。
     */
    String routeTask(String todosJson, String description, String prompt, String query,
                     String profileId, Object memoryId) {
        return routeTask(todosJson, description, prompt, query, profileId, null, memoryId);
    }

    /** 带 subagent_type 的 Task 分流（供模型走子代理语义时按档位派发）。 */
    String routeTask(String todosJson, String description, String prompt, String query,
                     String profileId, String subagentType, Object memoryId) {
        if (todosJson != null && !todosJson.isBlank()) {
            return todoWrite(todosJson, memoryId);
        }
        String task = joinTaskText(description, prompt, query);
        if (task.isBlank()) {
            return "Task 需要二选一：① todos=完整任务清单 JSON 数组（维护会话清单）"
                    + " ② description/prompt/query=子代理任务描述（派生子智能体）。"
                    + "本次未带可用参数，未执行任何操作。";
        }
        ScoutService scout = this.scoutService;
        if (scout == null) {
            return "Task 收到子代理任务（侦察档或执行档），但本实例未启用子代理能力"
                    + "（ScoutService 缺失），未执行。"
                    + "如要维护任务清单，请改用 todoWrite 传 todos 参数。";
        }
        if (isWritableTier(subagentType)) {
            String sessionId = memoryId == null ? null : memoryId.toString();
            return ScoutTools.formatWorker(scout.spawnWritable(task, profileId, sessionId));
        }
        // 只读档同样转发过程事件到主会话 SSE（PLAN-SUBAGENT-VISUAL）
        String sessionId = memoryId == null ? null : memoryId.toString();
        return ScoutTools.format(scout.spawn(task, profileId, sessionId));
    }

    /**
     * 是否为可写档 subagent_type（PLAN-WRITABLE-SUBAGENT）。
     *
     * <p>对齐 Claude Code 的类型名：{@code general-purpose} 是可写档（All tools），
     * {@code Explore} 是只读档。额外接受 {@code worker} 作为本项目自造档的别名。
     * 未知类型一律回落只读档——<b>默认最保守</b>：猜错类型时给只读能力，
     * 好过误给写能力。
     */
    static boolean isWritableTier(String subagentType) {
        if (subagentType == null || subagentType.isBlank()) {
            return false;
        }
        String t = subagentType.strip().toLowerCase(Locale.ROOT);
        return "general-purpose".equals(t) || "general_purpose".equals(t)
                || "generalpurpose".equals(t) || "worker".equals(t);
    }

    /** 侦察任务正文拼接：description/prompt/query 去空后按序拼接（模型常同时给摘要与详述）。 */
    private static String joinTaskText(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p == null || p.isBlank()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append(p.strip());
        }
        return sb.toString();
    }

    // ==================== 读回与注入（PLAN-DURABLE-IMPROVEMENTS P0-1） ====================

    /**
     * 读回当前会话的任务清单批次（PLAN-TASK-RAIL：当前批在前、已封批倒序）。memoryId 即
     * sessionId；读失败（旁路容错）返回空列表——注入与事件链路拿到空列表零注入零噪音。
     */
    public List<TodoStore.TodoBatch> currentBatches(Object memoryId) {
        if (memoryId == null) {
            return List.of();
        }
        try {
            return store.findBatches(String.valueOf(memoryId));
        } catch (Exception e) {
            log.warn("任务清单批次读回失败（注入跳过）: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 读回当前批（未封批）清单条目（promptSection 注入口径）：只注入当前批，
     * 封批历史与遗留数据不进 prompt。无当前批返回空列表。
     */
    public List<TodoStore.TodoItem> currentBatchItems(Object memoryId) {
        for (TodoStore.TodoBatch b : currentBatches(memoryId)) {
            if (b.closedAt() == null) {
                return b.items();
            }
        }
        return List.of();
    }

    /**
     * 读回当前会话的任务清单（落库原样，含已封批——历史兼容用途）。memoryId 即 sessionId。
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
     * PLAN-TASK-RAIL：带 id 注入——模型更新清单时原样回传 id 保持任务连续性。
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
            if (it.id() != null) {
                sb.append("（id:").append(it.id()).append('）');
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
     * <p>宽容层（2026-12-25 Task 别名报错排查）：模型传参常见五种滑法——裸键对象字面量
     * {@code [{content:...}]}（JSON5/JS 风格，Jackson 严格模式直接炸）、markdown 围栏包裹、
     * {@code {"todos":[...]}} 包装、单引号键值、尾逗号——先按标准 JSON 解析，失败则逐层
     * 降级重试（见 {@link #lenientParse}），全部失败才抛出原始错误。硬校验（content/status/
     * priority/上限）不受宽容影响：宽容只解决「解析」，不放松「校验」。
     *
     * @throws IllegalArgumentException JSON 不合法 / 缺 content / status 或 priority 取值非法
     *                                  / 条数或单条内容超限 / in_progress 超过上限
     */
    static List<TodoStore.TodoItem> parse(ObjectMapper mapper, String todosJson) {
        return parse(mapper, todosJson, AgentTuningSettings.DEFAULT_TODO_MAX_IN_PROGRESS);
    }

    /** 同时进行中的条目上限：设置项 agent.todo.max-in-progress 可配，缺省取默认值。 */
    int maxInProgress() {
        return tuningSettings == null ? AgentTuningSettings.DEFAULT_TODO_MAX_IN_PROGRESS
                : tuningSettings.todoMaxInProgress();
    }

    /** 带进行中上限的解析（PLAN-AUTO-PLAN-EXECUTE T5：执行阶段同批派给子代理的条目可同时进行中）。 */
    static List<TodoStore.TodoItem> parse(ObjectMapper mapper, String todosJson, int maxInProgress) {
        List<Map<String, Object>> raw = lenientParse(mapper, todosJson);
        if (raw == null) {
            throw new IllegalArgumentException(
                    "todos 必须是 JSON 数组字符串，例如 [{\"content\":\"第一步\",\"status\":\"pending\"}]");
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
            // PLAN-TASK-RAIL：可选 id（更新既有任务时模型回传；非 UUID/超长也接受——
            // 继承判定按字符串精确匹配，宽容不炸）
            String id = str(row.get("id"));
            if (id != null && id.isBlank()) {
                id = null;
            }
            items.add(new TodoStore.TodoItem(content, status, priority,
                    id, null, null, null, null, null));
        }
        if (inProgress > maxInProgress) {
            throw new IllegalArgumentException("同一时刻最多 " + maxInProgress + " 条 in_progress（当前 " + inProgress
                    + " 条），请把暂不做的改为 pending");
        }
        return items;
    }

    /**
     * 宽容解析：标准 JSON 失败时按模型常见滑法逐层降级重试。
     *
     * @return 解析出的原始对象列表；各层都失败返回 null（调用方报参数错误）
     */
    private static List<Map<String, Object>> lenientParse(ObjectMapper mapper, String todosJson) {
        if (todosJson == null || todosJson.isBlank()) {
            return null;
        }
        // 层 0：剥掉 markdown 代码围栏（```json … ``` / ``` … ```）
        String stripped = stripCodeFence(todosJson);
        // 层 1：标准 JSON 直解
        List<Map<String, Object>> r = tryRead(mapper, stripped);
        if (r != null) {
            return r;
        }
        // 层 2：{"todos":[...]} 对象包装（模型把参数名也带上了）
        try {
            Map<String, Object> wrapped = mapper.readValue(stripped,
                    new TypeReference<Map<String, Object>>() {});
            if (wrapped != null && wrapped.get("todos") instanceof List<?> inner) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> cast = (List<Map<String, Object>>) (List<?>) inner;
                return cast;
            }
        } catch (Exception ignored) {
            // 不是对象包装，继续降级
        }
        // 层 3：裸键对象字面量 [{content:...}]（JS/JSON5 风格，Task 别名报错的实锤形态）
        r = tryRead(mapper, quoteBareKeys(stripped));
        if (r != null) {
            return r;
        }
        // 层 4：单引号键值（JSON 不允许，但模型偶尔从 Python/JS 字面量照抄）。
        // 叠加裸键修复——裸键与单引号常同时出现（[{content:'x'}]），单独修一样救不了
        r = tryRead(mapper, singleToDoubleQuotes(quoteBareKeys(stripped)));
        if (r != null) {
            return r;
        }
        // 层 5：尾逗号（[...,...,] —— Jackson 严格模式拒绝），同样叠加前两层修复
        r = tryRead(mapper, singleToDoubleQuotes(quoteBareKeys(stripped))
                .replaceAll(",\\s*([\\]}])", "$1"));
        return r;
    }

    /** markdown 代码围栏剥离：```json\n…\n``` 或 ```\n…\n```。 */
    private static String stripCodeFence(String s) {
        String t = s.strip();
        if (t.startsWith("```")) {
            int firstNl = t.indexOf('\n');
            if (firstNl >= 0) {
                t = t.substring(firstNl + 1);
            } else {
                return t;
            }
            int end = t.lastIndexOf("```");
            if (end >= 0) {
                t = t.substring(0, end);
            }
        }
        return t.strip();
    }

    /**
     * 裸键加引号：{@code content:} → {@code "content":}。只在「冒号紧随的裸标识符」处补引号，
     * 值里的已引号字符串不受影响（其冒号在引号内，正则不识别为键位）。
     * 字符串值本身含 {@code word:} 形态的风险场景（如 content:"步骤:xx"）——该冒号在引号内，
     * 不匹配裸键模式，安全。
     */
    private static String quoteBareKeys(String s) {
        // 键位 = 行首/逗号/左括号后的空白处，裸标识符 + 冒号
        return s.replaceAll(
                "(?m)(^|[\\[{,]\\s*)([A-Za-z_$][\\w$]*)(\\s*:)",
                "$1\"$2\"$3");
    }

    /** 单引号键值转双引号：只在 JSON 结构位（键位/冒号后的值）把 ' 换成 "。粗粒度全替，
     *  内容里含撇号（英文缩写 don't）会误伤——该层只在标准解析已失败后才走到，可接受。 */
    private static String singleToDoubleQuotes(String s) {
        return s.replace('\'', '"');
    }

    /** 尝试按 List<Map> 读 JSON；失败返回 null 不抛。 */
    private static List<Map<String, Object>> tryRead(ObjectMapper mapper, String s) {
        try {
            return mapper.readValue(s, new TypeReference<>() {});
        } catch (Exception e) {
            return null;
        }
    }

    /** 渲染写入回执：确认 + 完整清单（带 id，模型可据此在后续更新中回传）。 */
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
            if (it.id() != null) {
                sb.append("（id:").append(it.id()).append('）');
            }
            sb.append('\n');
        }
        return sb.toString().strip();
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }
}
