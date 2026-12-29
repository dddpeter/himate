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
import java.util.LinkedHashMap;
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
    /** TodoItem 的字段名集合：Java toString 解析时用于识别「下一个键的起点」。
     *  按已知字段判定而不是「任意标识符」，否则内容里的 {@code a, b = c} 会被切断。 */
    private static final Set<String> KNOWN_KEYS = Set.of("content", "id", "status", "priority", "todos");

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
        if (r != null) {
            return r;
        }
        // 层 6：Java toString 形态（2026-12-29 实锤根因）。
        // 工具形参是 String todosJson，模型把 todos 传成 JSON 数组时框架做 JSON→Java 映射，
        // 实际传进来的不是 JSON 而是 List.toString()：`[{content=…, status=completed}]`——
        // 键值用等号、字符串不加引号。前面五层全指望冒号/引号/逗号，对这种形态一律无效。
        // 放最后：只在所有 JSON 尝试都失败后才用，不影响任何既有成功路径。
        if (looksLikeJavaToString(stripped)) {
            return parseJavaToString(stripped);
        }
        return null;
    }

    /**
     * 判定是否为 Java {@code toString()} 形态（如 {@code [{content=a, status=completed}]}）。
     *
     * <p>三个条件同时成立才算：以 {@code [} 或 {@code {} 开头；引号之外含 {@code =}；
     * 引号之外不含 {@code ":}（JSON 的键值分隔符）。第三条是保险丝——合法 JSON 里
     * 字符串值内部可能有 {@code =}（如 {@code "url":"a=1"}），但那种等号在引号内不算数，
     * 而 JSON 的 {@code "key":} 一定在引号外出现。
     */
    private static boolean looksLikeJavaToString(String s) {
        if (s == null || s.length() < 2) {
            return false;
        }
        char first = s.charAt(0);
        if (first != '[' && first != '{') {
            return false;
        }
        boolean eqOutside = false;
        boolean jsonPairOutside = false;
        boolean inQuote = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') {
                inQuote = !inQuote;
            } else if (!inQuote) {
                if (c == '=') {
                    eqOutside = true;
                } else if (c == ':' && i > 0 && s.charAt(i - 1) == '"') {
                    // JSON 的 "key": 一定在引号外出现。但值内部也可能有 "a":b 这种内容，
                    // 所以只有「键位」才算——键位后面紧跟的不是值而是新的 {" 或 ," 结构。
                    // 简化判据：出现过一对完整的 "…": 即视为 JSON（toString 的输出里
                    // 键永远无引号、值用 = 连接，不会产生 "key": 形态）。
                    jsonPairOutside = true;
                }
            }
        }
        if (jsonPairOutside) {
            return false; // 有 JSON 键值对特征，不是 toString
        }
        return eqOutside;
    }

    /**
     * 解析 Java {@code toString()} 形态为对象列表。
     *
     * <p>用递归下降而不是正则：content 里含逗号、等号、方括号都是常态
     * （实测样本有 {@code "改 a,b = c，加 [x]"}），正则处理不了引号与嵌套。
     *
     * @return 解析出的列表；结构不对（顶层不是 List、元素不是 Map）返回 null
     */
    private static List<Map<String, Object>> parseJavaToString(String s) {
        JavaToStringParser parser = new JavaToStringParser(s);
        Object parsed = parser.parse();
        if (!parser.isFullyConsumed()) {
            return null; // 尾部有残留（如 "[]x"）——不是合法 toString，别硬认
        }
        List<?> list;
        if (parsed instanceof List<?> asList) {
            list = asList;
        } else if (parsed instanceof Map<?, ?> outer && outer.get("todos") instanceof List<?> inner) {
            // 顶层是 Map：取 todos 键的值（模型连参数名一起塞进来的形态）
            list = inner;
        } else {
            return null;
        }
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                return null;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                row.put(String.valueOf(e.getKey()), e.getValue());
            }
            out.add(row);
        }
        return out;
    }

    /**
     * Java {@code Map.toString()} / {@code List.toString()} 的最小递归下降解析器。
     *
     * <p>只认四种结构：List（{@code [..]}）、Map（{@code {k=v,..}}）、双引号字符串、
     * 裸值（无引号，遇到顶层分隔符即止）。裸值原样保留为 String——不猜数字/布尔类型，
     * 因为 TodoTools 后续都按 String 读（{@link #str}），转了反而多一层转换风险。
     *
     * <p>全程跟踪引号状态与括号深度，保证内容里的 {@code , = [ ] { }} 不被当结构字符。
     */
    private static final class JavaToStringParser {
        private final String src;
        private int pos;

        JavaToStringParser(String src) {
            this.src = src;
            this.pos = 0;
        }

        Object parse() {
            skipWs();
            Object v = parseValue();
            skipWs();
            return v;
        }

        /** 整串是否被完整消费（尾部无残留）。{@code []x} 这类要判废。 */
        boolean isFullyConsumed() {
            return pos >= src.length();
        }

        private Object parseValue() {
            skipWs();
            if (pos >= src.length()) {
                return null;
            }
            char c = src.charAt(pos);
            if (c == '[' && looksLikeListStart()) {
                return parseList();
            }
            if (c == '{' && looksLikeMapStart()) {
                return parseMap();
            }
            if (c == '"') {
                return parseQuoted();
            }
            return parseBare();
        }

        /** {@code [} 是否真的开启列表：后面（跳过空白）必须是 {@code { [ " ]} 之一。
         *
         *  <p>裸值里 {@code [受阻]} 这种方括号前缀很常见（项目约定的受阻标记），
         *  见到 {@code [} 就进 parseList 会把内容当结构解析、整串失败。 */
        private boolean looksLikeListStart() {
            int i = pos + 1;
            while (i < src.length() && Character.isWhitespace(src.charAt(i))) {
                i++;
            }
            if (i >= src.length()) {
                return false;
            }
            char c = src.charAt(i);
            return c == '{' || c == '[' || c == '"' || c == ']';
        }

        /** {@code {} 是否真的开启 Map：后面（跳过空白）必须是 {@code 已知字段名=}、{@code "} 或 {@code }}。 */
        private boolean looksLikeMapStart() {
            int i = pos + 1;
            while (i < src.length() && Character.isWhitespace(src.charAt(i))) {
                i++;
            }
            if (i >= src.length()) {
                return false;
            }
            char c = src.charAt(i);
            if (c == '}' || c == '"') {
                return true;
            }
            int keyStart = i;
            while (i < src.length()) {
                char k = src.charAt(i);
                if (Character.isLetterOrDigit(k) || k == '_' || k == '$') {
                    i++;
                    continue;
                }
                break;
            }
            if (i == keyStart) {
                return false;
            }
            if (!KNOWN_KEYS.contains(src.substring(keyStart, i))) {
                return false;
            }
            while (i < src.length() && Character.isWhitespace(src.charAt(i))) {
                i++;
            }
            return i < src.length() && src.charAt(i) == '=';
        }

        private List<Object> parseList() {
            List<Object> list = new ArrayList<>();
            pos++; // 吃掉 [
            skipWs();
            if (pos < src.length() && src.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (pos < src.length()) {
                Object v = parseValue();
                list.add(v);
                skipWs();
                if (pos >= src.length()) {
                    break;
                }
                char c = src.charAt(pos);
                if (c == ',') {
                    pos++;
                    skipWs();
                    if (pos < src.length() && src.charAt(pos) == ']') { // 尾逗号
                        pos++;
                        break;
                    }
                    continue;
                }
                if (c == ']') {
                    pos++;
                    break;
                }
                break; // 结构异常，停止
            }
            return list;
        }

        private Map<String, Object> parseMap() {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++; // 吃掉 {
            skipWs();
            if (pos < src.length() && src.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (pos < src.length()) {
                skipWs();
                String key = readKey();
                skipWs();
                if (pos >= src.length() || src.charAt(pos) != '=') {
                    break; // 不是 k=v 结构
                }
                pos++; // 吃掉 =
                Object v = parseValue();
                map.put(key, v);
                skipWs();
                if (pos >= src.length()) {
                    break;
                }
                char c = src.charAt(pos);
                if (c == ',') {
                    pos++;
                    skipWs();
                    if (pos < src.length() && src.charAt(pos) == '}') { // 尾逗号
                        pos++;
                        break;
                    }
                    continue;
                }
                if (c == '}') {
                    pos++;
                    break;
                }
                break;
            }
            return map;
        }

        /** 键：引号包裹则去引号，否则读到 = 为止（两侧去空白）。 */
        private String readKey() {
            if (pos < src.length() && src.charAt(pos) == '"') {
                return parseQuoted();
            }
            int start = pos;
            while (pos < src.length() && src.charAt(pos) != '=') {
                pos++;
            }
            return src.substring(start, pos).strip();
        }

        private String parseQuoted() {
            pos++; // 吃掉开引号
            StringBuilder sb = new StringBuilder();
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == '\\' && pos + 1 < src.length()) {
                    sb.append(src.charAt(pos + 1));
                    pos += 2;
                    continue;
                }
                if (c == '"') {
                    pos++;
                    break;
                }
                sb.append(c);
                pos++;
            }
            return sb.toString();
        }

        /** 裸值：读到「后面跟着已知字段=的顶层逗号」或外层结构闭合为止。
         *
         * <p>难点：真实 todo 内容里逗号、方括号、花括号都常见——实测样本有
         * {@code content=[受阻] 静置 CPU 实测（基线 61.5%）}、{@code content=改 a,b = c，加 [x] 和 {y}}。
         *
         * <p>两条判据同时用：
         * <ol>
         *   <li><b>括号必须配对</b>：值内的 {@code [ ] { }} 计入深度，只有深度回到 0 时
         *       遇到的闭合符才属于外层容器。不加深度跟踪会把 {@code {y}} 的 {@code }}
         *       当成 map 结束，内容被截断。</li>
         *   <li><b>逗号是否为分隔符</b>：逗号后（跳过空白）若是已知字段名 + 等号，
         *       才是下一个键；否则是内容里的逗号，继续读。</li>
         * </ol>
         */
        private String parseBare() {
            int start = pos;
            boolean inQuote = false;
            int depth = 0;
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == '"') {
                    inQuote = !inQuote;
                } else if (!inQuote) {
                    if (c == '[' || c == '{') {
                        depth++;
                    } else if (c == ']' || c == '}') {
                        if (depth == 0) {
                            break; // 外层容器闭合
                        }
                        depth--;
                    } else if (c == ',' && depth == 0 && startsNextEntry(pos + 1)) {
                        break; // 下一个键的起点
                    }
                }
                pos++;
            }
            return src.substring(start, pos).strip();
        }

        /** 逗号之后（跳过空白）是否为「已知字段名 + 等号」——Java toString 的下一个键。
         *
         * <p>不能用「任意标识符 + 等号」判定：{@code content=改 a, b = c} 里的 {@code b =}
         * 长得跟键一模一样，会把内容切断。Java 的 toString 只会输出对象的真实字段，
         * 而 TodoItem 的字段是有限集，故按已知字段名判定——内容里恰好出现
         * {@code ", status="} 这种字面的概率极低，且真出现也只是多切一条，不会崩。
         */
        private boolean startsNextEntry(int from) {
            int i = from;
            while (i < src.length() && Character.isWhitespace(src.charAt(i))) {
                i++;
            }
            int keyStart = i;
            while (i < src.length()) {
                char c = src.charAt(i);
                if (Character.isLetterOrDigit(c) || c == '_' || c == '$') {
                    i++;
                    continue;
                }
                break;
            }
            if (i == keyStart) {
                return false;
            }
            String key = src.substring(keyStart, i);
            if (!KNOWN_KEYS.contains(key)) {
                return false;
            }
            while (i < src.length() && Character.isWhitespace(src.charAt(i))) {
                i++;
            }
            return i < src.length() && src.charAt(i) == '=';
        }

        private void skipWs() {
            while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) {
                pos++;
            }
        }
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

    /** 尝试按 List<Map> 读 JSON；失败或尾部有残留（如 {@code []x}）返回 null 不抛。
     *
     * <p>尾部校验不可省：Jackson 的 {@code readValue("[]x", List)} 会返回空列表并且
     * 不报错——它在解析完第一个值后就停，不检查剩余字符。不加校验的话，
     * {@code "[]x"} 这种畸形串会被当成「清空清单」静默执行。
     */
    private static List<Map<String, Object>> tryRead(ObjectMapper mapper, String s) {
        try {
            List<Map<String, Object>> r = mapper.readValue(s, new TypeReference<>() {});
            if (!isFullyConsumedByJson(mapper, s)) {
                return null;
            }
            return r;
        } catch (Exception e) {
            return null;
        }
    }

    /** JSON 是否被完整消费：用流式解析确认第一个值之后没有非空白残留。 */
    private static boolean isFullyConsumedByJson(ObjectMapper mapper, String s) {
        try (var parser = mapper.getFactory().createParser(s)) {
            if (parser.nextToken() == null) {
                return false; // 空输入不算合法
            }
            parser.skipChildren(); // 跳过第一个完整值
            return parser.nextToken() == null; // 后面不应再有值
        } catch (Exception e) {
            return false;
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
