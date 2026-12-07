package top.dddpeter.himate.cron;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.db.CronJobStore;
import top.dddpeter.himate.db.SessionMetaStore;

import java.util.List;
import java.util.Map;

/** 定时任务 REST（设置页管理用；模型侧入口在 {@link CronTools}）。 */
@RestController
@RequestMapping("/api/v1/himate")
public class CronController {

    private final CronJobStore jobStore;
    private final CronManager manager;

    public CronController(CronJobStore jobStore, CronManager manager) {
        this.jobStore = jobStore;
        this.manager = manager;
    }

    /** 任务清单（可选按会话过滤）。 */
    @GetMapping("/cron/jobs")
    public Map<String, Object> list(@RequestParam(required = false) String sessionId) {
        List<Map<String, Object>> items = (sessionId == null || sessionId.isBlank()
                ? jobStore.listAll()
                : jobStore.listBySession(sessionId)).stream().map(jobStore::toMap).toList();
        return Map.of("jobs", items);
    }

    /** 新建任务（设置页表单；字段校验与工具面同一套）。 */
    @PostMapping("/cron/jobs")
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        try {
            // 评审 C1：REST 面此前直调 store，缺参撞 NOT NULL 变 500、非法 spec 入库后仍返回 ok:true
            String name = str(body, "name");
            String spec = str(body, "scheduleSpec");
            String sessionId = str(body, "sessionId");
            CronTools.validateCommon(name, spec, str(body, "taskType"), str(body, "prompt"));
            if (sessionId == null || sessionId.isBlank()) {
                return Map.of("ok", false, "error", "sessionId 不能为空");
            }
            // 评审 P2-2：非法 id 入库后每轮投递在 ensureSession 静默失败，入口即拦
            if (!SessionMetaStore.SAFE_ID.matcher(sessionId).matches()) {
                return Map.of("ok", false, "error", "sessionId 格式非法");
            }
            CronJobStore.CronJob job = jobStore.create(
                    name,
                    spec,
                    sessionId,
                    str(body, "prompt"),
                    str(body, "taskType"),
                    body.get("modelId") == null ? null : str(body, "modelId"));
            manager.reschedule(job.id());
            return Map.of("ok", true, "job", jobStore.toMap(job));
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", e.getMessage());
        }
    }

    /** 修改任务字段。 */
    @PutMapping("/cron/jobs/{id}")
    public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        CronJobStore.CronJob existing = jobStore.findById(id);
        if (existing == null) {
            return Map.of("ok", false, "error", "任务不存在：" + id);
        }
        try {
            CronTools.validateCommon(str(body, "name"), str(body, "scheduleSpec"),
                    str(body, "taskType"), str(body, "prompt"));
            CronJobStore.CronJob updated = jobStore.update(id,
                    str(body, "name"),
                    str(body, "scheduleSpec"),
                    str(body, "prompt"),
                    str(body, "taskType"),
                    body.get("modelId") == null ? existing.modelId() : str(body, "modelId"));
            manager.reschedule(id);
            return Map.of("ok", true, "job", jobStore.toMap(updated));
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", e.getMessage());
        }
    }

    /** 启/停任务。 */
    @PutMapping("/cron/jobs/{id}/enabled")
    public Map<String, Object> setEnabled(@PathVariable String id, @RequestBody Map<String, Object> body) {
        boolean enabled = body != null && Boolean.parseBoolean(String.valueOf(body.get("enabled")));
        if (!jobStore.setEnabled(id, enabled)) {
            return Map.of("ok", false, "error", "任务不存在：" + id);
        }
        manager.reschedule(id);
        return Map.of("ok", true, "enabled", enabled);
    }

    /** 立即手跑一次（异步投递，结果落 last_status）。 */
    @PostMapping("/cron/jobs/{id}/run")
    public Map<String, Object> runNow(@PathVariable String id) {
        if (jobStore.findById(id) == null) {
            return Map.of("ok", false, "error", "任务不存在：" + id);
        }
        manager.runNow(id);
        return Map.of("ok", true);
    }

    /** 删除任务。 */
    @DeleteMapping("/cron/jobs/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        manager.cancel(id);
        boolean removed = jobStore.delete(id);
        return removed ? Map.of("ok", true) : Map.of("ok", false, "error", "任务不存在：" + id);
    }

    private static String str(Map<String, Object> body, String key) {
        Object v = body == null ? null : body.get(key);
        return v == null ? null : String.valueOf(v);
    }
}
