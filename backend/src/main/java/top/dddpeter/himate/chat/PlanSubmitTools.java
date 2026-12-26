package top.dddpeter.himate.chat;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.config.AgentTuningSettings;
import top.dddpeter.himate.db.TodoStore;
import top.dddpeter.himate.tools.FileTools;
import top.dddpeter.himate.tools.ShellConfirmService;
import top.dddpeter.himate.tools.StopCheck;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 计划出口工具（PLAN-AUTO-PLAN-EXECUTE T2/T3，吸收自 deepseek-harness 的 exit_plan_mode）。
 *
 * <p>计划只有经 {@code submitPlan} 提交才生效：校验通过 →（可选）用户确认 → 存档到项目
 * {@code docs/plans/} → 计划末尾的 {@code - [ ]} 执行清单直接落成会话任务清单 → 进入执行阶段。
 * 同一回合的工具循环接着往下跑，写类工具随阶段切换解锁，不必新开回合。
 *
 * <p>清单由服务端落库而不靠模型再调一次 todoWrite：计划与清单出自同一份文本，不会走样。
 * 审批默认自动放行；开启后走与危险命令同一条确认卡链路（{@link ShellConfirmService}），不新造审批。
 */
@Component
public class PlanSubmitTools {

    private static final Logger log = LoggerFactory.getLogger(PlanSubmitTools.class);

    /** 未完成的勾选清单行：`- [ ] 内容`（圆点、星号、加号均可）；`[x]` 视为已完成，不进清单。 */
    private static final Pattern CHECKLIST = Pattern.compile("(?m)^\\s*[-*+]\\s+\\[\\s]\\s*(.+?)\\s*$");

    /** 提交计划的最短字数：放行「误判进规划」的琐碎任务交一份简短计划，不为凑字数注水。 */
    static final int MIN_SUBMIT_CHARS = 60;

    /** 计划审批等待上限（秒）：须小于工具级全局超时默认 120s，否则外层先掐断、确认卡悬空。 */
    static final long APPROVAL_TIMEOUT_SECONDS = 100;

    /** 单条清单内容上限（与 TodoTools 的 content 上限同口径）。 */
    private static final int MAX_ITEM_LEN = 1000;

    private static final String KIND = "plan";

    private final TodoStore todoStore;
    private final PlanArchiveService planArchive;
    private final WorkStageService workStages;
    private final AgentTuningSettings tuningSettings;
    private final ShellConfirmService confirmService;

    /** 确认请求的监听（流式链路据此往聊天窗口推确认卡），按会话持有——各会话的流可并发。 */
    private final ConcurrentHashMap<String, FileTools.ConfirmNotifier> notifiers = new ConcurrentHashMap<>();

    public PlanSubmitTools(TodoStore todoStore, PlanArchiveService planArchive, WorkStageService workStages,
                           AgentTuningSettings tuningSettings, ShellConfirmService confirmService) {
        this.todoStore = todoStore;
        this.planArchive = planArchive;
        this.workStages = workStages;
        this.tuningSettings = tuningSettings;
        this.confirmService = confirmService;
    }

    /**
     * 提交计划并请求进入执行阶段。
     *
     * @param plan     完整的 Markdown 计划：以 # 标题开头，末尾带执行清单
     * @param memoryId 会话 id（框架注入）
     * @return 给模型的回执：批准进入执行，或未通过校验的具体原因
     */
    @Tool("提交计划并请求进入执行阶段。计划须为完整 Markdown：以 # 标题开头，写明目标与验收标准、"
            + "按子系统分组的改动、接口与数据流变化、边界与失败处理、测试，末尾一份 `- [ ]` 执行清单"
            + "（至少 1 条）。执行清单会直接落成任务清单（等价 todoWrite），批准后写类工具解锁、"
            + "同一回合直接开始执行，不必再调 todoWrite 重建清单。")
    public String submitPlan(@P(value = "完整的 Markdown 计划：# 标题开头，末尾带 `- [ ]` 执行清单",
            name = "plan", required = true) String plan,
            @ToolMemoryId Object memoryId) {
        String sessionId = memoryId == null ? null : memoryId.toString();
        if (sessionId == null || sessionId.isBlank()) {
            return "缺少会话上下文，无法提交计划。";
        }
        StopCheck.throwIfStopped(sessionId);
        String body = plan == null ? "" : plan.strip();
        String problem = validate(body);
        if (problem != null) {
            return "计划未通过校验：" + problem + "。请修改后重新调用 submitPlan 提交完整计划。";
        }
        String title = titleOf(body);
        if (tuningSettings.planRequireApproval() && !approved(sessionId, title)) {
            return "计划未获用户批准（被拒绝或超时）。请根据用户反馈修订后重新提交，不要直接开始执行。";
        }
        // 简短计划（误判进规划的琐碎任务）不落 docs/plans，免得污染存档目录
        String path = body.length() >= PlanArchiveService.MIN_PLAN_CHARS ? planArchive.archive(sessionId, body) : null;
        int seeded = seedChecklist(todoStore, sessionId, body);
        workStages.enterExecute(sessionId, path);
        log.info("计划已批准进入执行阶段: sessionId={} archived={} seeded={}",
                sessionId, path != null, seeded);
        if (seeded == 0) {
            return "计划已批准并进入执行阶段，但执行清单落库失败。请先调用 todoWrite 按计划里的执行清单"
                    + "建立任务清单，再逐项执行。";
        }
        return "计划已批准并进入执行阶段" + (path == null ? "" : "，已存档：" + path)
                + "。执行清单已建立（" + seeded + " 项）。现在按清单执行：每项开工标 in_progress、"
                + "完成含验证后标 completed；清单没做完就收尾会被拦下自动续跑。"
                + WorkStageService.BLOCKED_EXIT;
    }

    /** 校验（纯函数）：通过返回 null，否则返回具体缺什么。 */
    static String validate(String body) {
        if (body.isEmpty()) {
            return "计划为空";
        }
        if (!body.startsWith("#")) {
            return "计划必须以 # 标题开头";
        }
        if (body.length() < MIN_SUBMIT_CHARS) {
            return "计划过短（不足 " + MIN_SUBMIT_CHARS + " 字）";
        }
        if (checklistOf(body).isEmpty()) {
            return "缺少执行清单：末尾需至少 1 条 `- [ ] 内容` 条目";
        }
        return null;
    }

    /** 计划标题：首个 # 行去掉井号；异常形态回落首行。 */
    static String titleOf(String body) {
        for (String line : body.split("\n")) {
            String t = line.strip();
            if (t.startsWith("#")) {
                return t.replaceFirst("^#+\\s*", "").strip();
            }
        }
        return body.strip().split("\n")[0].strip();
    }

    /** 提取未完成的勾选清单行内容（超长条目截断到上限）。 */
    static List<String> checklistOf(String body) {
        List<String> out = new ArrayList<>();
        if (body == null) {
            return out;
        }
        Matcher m = CHECKLIST.matcher(body);
        while (m.find()) {
            String content = m.group(1).strip();
            if (content.isEmpty()) {
                continue;
            }
            out.add(content.length() > MAX_ITEM_LEN ? content.substring(0, MAX_ITEM_LEN) : content);
        }
        return out;
    }

    /**
     * 把计划里的执行清单落成会话当前批任务清单（全部 pending）。
     *
     * @return 落库条数；无清单或落库失败返回 0（失败只告警，由调用方决定如何提示模型）
     */
    public static int seedChecklist(TodoStore todoStore, String sessionId, String plan) {
        List<String> items = checklistOf(plan);
        if (todoStore == null || sessionId == null || sessionId.isBlank() || items.isEmpty()) {
            return 0;
        }
        try {
            List<TodoStore.TodoItem> todos = new ArrayList<>(items.size());
            for (String content : items) {
                todos.add(new TodoStore.TodoItem(content, "pending", null));
            }
            todoStore.replace(sessionId, todos);
            return todos.size();
        } catch (Exception e) {
            log.warn("计划执行清单落库失败（忽略）: sessionId={} {}", sessionId, e.getMessage());
            return 0;
        }
    }

    /** 挂/摘某会话的确认通知（流式链路进 hub 前挂上，流结束摘除）；传 null 即摘除。 */
    public void setConfirmNotifier(String sessionId, FileTools.ConfirmNotifier notifier) {
        if (sessionId == null) {
            return;
        }
        if (notifier == null) {
            notifiers.remove(sessionId);
        } else {
            notifiers.put(sessionId, notifier);
        }
    }

    /** 用户确认计划：登记确认 → 推卡 → 等回执。无确认服务（测试环境）按放行。 */
    private boolean approved(String sessionId, String title) {
        if (confirmService == null) {
            return true;
        }
        String description = "执行计划：" + title;
        String id = confirmService.request(sessionId, KIND, description, KIND, null);
        FileTools.ConfirmNotifier notifier = notifiers.get(sessionId);
        if (notifier != null) {
            notifier.onRequested(id, description, KIND);
        }
        log.info("计划等待用户确认: id={} session={} title={}", id, sessionId, title);
        return confirmService.await(id, APPROVAL_TIMEOUT_SECONDS, sessionId);
    }
}
