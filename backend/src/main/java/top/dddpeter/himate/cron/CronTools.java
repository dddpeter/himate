package top.dddpeter.himate.cron;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.CronJobStore;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 定时任务工具（PLAN-CAPABILITY-UPGRADES 一）：把 cron 暴露给模型——用户说
 * 「每天 9 点提醒我喝水」时由模型调用 create 自建任务。防滥用照抄 Octop：
 * 任务只能绑<b>当前会话</b>（memoryId 即会话）；name≤80/prompt≤2000 钳制；
 * task_type 描述里写选型指导（固定提醒用 TEXT，需分析新数据才用 AGENT）。
 * 执行调度在 {@link CronManager}；投递见 {@link CronDelivery}（普通 chat 链路执行，无 HITL 强制）。
 */
@Component
public class CronTools {

    private static final Logger log = LoggerFactory.getLogger(CronTools.class);

    private static final int MAX_NAME = 80;
    private static final int MAX_PROMPT = 2000;

    private final CronJobStore jobStore;
    private final CronManager manager;

    public CronTools(CronJobStore jobStore, CronManager manager) {
        this.jobStore = jobStore;
        this.manager = manager;
    }

    @Tool("查看当前会话的定时任务列表。返回每个任务的名称、触发描述、类型（TEXT=直推不烧token / AGENT=每轮跑LLM）、"
            + "启用状态与上次执行结果。")
    public String cronjobList(@ToolMemoryId Object memoryId) {
        String sessionId = sessionIdOf(memoryId);
        List<CronJobStore.CronJob> jobs = jobStore.listBySession(sessionId);
        if (jobs.isEmpty()) {
            return "当前会话还没有定时任务。";
        }
        StringBuilder sb = new StringBuilder("共 " + jobs.size() + " 个定时任务：\n");
        for (CronJobStore.CronJob j : jobs) {
            sb.append("- ").append(j.id()).append(" 「").append(j.name()).append("」 ")
                    .append(j.scheduleSpec()).append(" [").append(j.taskType()).append("] ")
                    .append(j.enabled() ? "启用中" : "已停用");
            if (!j.lastStatus().isBlank()) {
                sb.append("，上次：").append(j.lastStatus())
                        .append(j.lastError().isBlank() ? "" : "（" + j.lastError() + "）");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    @Tool("新建一个定时任务（只能绑定当前会话）。"
            + "scheduleSpec 三选一：cron:<分 时 日 月 周 五字段，如 cron:0 9 * * *> / interval:<秒数> / "
            + "date:<ISO8601 本地时间，一次性，如 date:2026-12-08T09:00:00>。"
            + "taskType 选型：固定提醒/固定文案用 TEXT（到点直接推送，不烧 token）；"
            + "需要模型分析新数据或与环境交互才用 AGENT（每轮真实跑一次 LLM）。"
            + "prompt 是到点要投递的内容：TEXT 型=推送文案本身；AGENT 型=让模型执行的指令。")
    public String cronjobCreate(@P("任务名（≤80 字，会话内唯一即可）") String name,
                                @P("触发描述：cron:<5字段> / interval:<秒> / date:<ISO8601>") String scheduleSpec,
                                @P("任务类型：TEXT 或 AGENT") String taskType,
                                @P("到点投递的内容（TEXT=文案本身；AGENT=执行指令），≤2000 字") String prompt,
                                @ToolMemoryId Object memoryId) {
        String sessionId = sessionIdOf(memoryId);
        try {
            CronJobStore.CronJob job = createValidated(name, scheduleSpec, taskType, prompt, sessionId, null);
            manager.reschedule(job.id());
            return "已创建定时任务 " + job.id() + " 「" + job.name() + "」：" + job.scheduleSpec()
                    + " [" + job.taskType() + "]，到点会投递到本会话。";
        } catch (IllegalArgumentException e) {
            return "创建失败：" + e.getMessage() + "。请修正后重试，不要反复用同样的参数。";
        }
    }

    @Tool("修改定时任务的内容（名称/触发描述/类型/提示词）。只改启用状态请用 cronjob_set_enabled。")
    public String cronjobUpdate(@P("任务 id（先 cronjob_list 查到）") String jobId,
                                @P("新任务名") String name,
                                @P("新触发描述") String scheduleSpec,
                                @P("新任务类型：TEXT 或 AGENT") String taskType,
                                @P("新投递内容") String prompt,
                                @ToolMemoryId Object memoryId) {
        String sessionId = sessionIdOf(memoryId);
        CronJobStore.CronJob existing = jobStore.findById(jobId);
        if (existing == null || !existing.sessionId().equals(sessionId)) {
            return "任务不存在或不属于当前会话：" + jobId;
        }
        try {
            validateCommon(name, scheduleSpec, taskType, prompt);
            CronJobStore.CronJob updated =
                    jobStore.update(jobId, name, scheduleSpec, prompt, taskType, existing.modelId());
            manager.reschedule(jobId);
            return updated == null ? "任务不存在：" + jobId
                    : "已更新任务 " + jobId + "：「" + updated.name() + "」 " + updated.scheduleSpec();
        } catch (IllegalArgumentException e) {
            return "修改失败：" + e.getMessage();
        }
    }

    @Tool("删除一个定时任务。删除前建议向用户确认。")
    public String cronjobDelete(@P("任务 id") String jobId, @ToolMemoryId Object memoryId) {
        String sessionId = sessionIdOf(memoryId);
        CronJobStore.CronJob existing = jobStore.findById(jobId);
        if (existing == null || !existing.sessionId().equals(sessionId)) {
            return "任务不存在或不属于当前会话：" + jobId;
        }
        manager.cancel(jobId);
        jobStore.delete(jobId);
        return "已删除定时任务 " + jobId + "「" + existing.name() + "」。";
    }

    @Tool("启用或停用一个定时任务（不删除，停用后可再启用）。")
    public String cronjobSetEnabled(@P("任务 id") String jobId,
                                    @P("true=启用 / false=停用") boolean enabled,
                                    @ToolMemoryId Object memoryId) {
        String sessionId = sessionIdOf(memoryId);
        CronJobStore.CronJob existing = jobStore.findById(jobId);
        if (existing == null || !existing.sessionId().equals(sessionId)) {
            return "任务不存在或不属于当前会话：" + jobId;
        }
        jobStore.setEnabled(jobId, enabled);
        manager.reschedule(jobId);
        return (enabled ? "已启用" : "已停用") + "定时任务 " + jobId + "「" + existing.name() + "」。";
    }

    @Tool("立即手动执行一次定时任务（不改变既有排程；结果写进任务的最近执行状态）。")
    public String cronjobRunNow(@P("任务 id") String jobId, @ToolMemoryId Object memoryId) {
        String sessionId = sessionIdOf(memoryId);
        CronJobStore.CronJob existing = jobStore.findById(jobId);
        if (existing == null || !existing.sessionId().equals(sessionId)) {
            return "任务不存在或不属于当前会话：" + jobId;
        }
        manager.runNow(jobId);
        return "已提交手动执行（异步），结果稍后写进任务状态，可用 cronjob_list 查看。";
    }

    // ==================== 校验与辅助 ====================

    private CronJobStore.CronJob createValidated(String name, String scheduleSpec, String taskType,
                                                 String prompt, String sessionId, String modelId) {
        validateCommon(name, scheduleSpec, taskType, prompt);
        return jobStore.create(name.trim(), scheduleSpec.trim(), sessionId, prompt.trim(),
                taskType.trim().toUpperCase(), modelId);
    }

    /** 字段校验（工具面与 REST 面共用，评审 C1：controller 不得绕过）。包私有供同包 controller 调用。 */
    static void validateCommon(String name, String scheduleSpec, String taskType, String prompt) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("任务名不能为空");
        }
        if (name.trim().length() > MAX_NAME) {
            throw new IllegalArgumentException("任务名过长（>" + MAX_NAME + " 字）");
        }
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("投递内容不能为空");
        }
        if (prompt.trim().length() > MAX_PROMPT) {
            throw new IllegalArgumentException("投递内容过长（>" + MAX_PROMPT + " 字）");
        }
        String type = taskType == null ? "" : taskType.trim().toUpperCase();
        if (!"TEXT".equals(type) && !"AGENT".equals(type)) {
            throw new IllegalArgumentException("任务类型必须是 TEXT 或 AGENT：" + taskType);
        }
        CronSpec.parse(scheduleSpec); // 非法即抛
    }

    private static String sessionIdOf(Object memoryId) {
        return memoryId == null ? null : memoryId.toString();
    }

    /** controller 复用的展示视图。 */
    public Map<String, Object> toMap(CronJobStore.CronJob job) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<>(jobStore.toMap(job));
        return m;
    }
}
