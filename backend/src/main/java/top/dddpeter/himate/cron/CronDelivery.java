package top.dddpeter.himate.cron;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.CronJobStore;
import top.dddpeter.himate.memory.SessionMessageStore;
import top.dddpeter.himate.model.ChatRequest;
import top.dddpeter.himate.model.ChatResponse;
import top.dddpeter.himate.service.HiMateService;
import top.dddpeter.himate.tools.HitlPolicyService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 定时任务投递（PLAN-CAPABILITY-UPGRADES 一）。
 *
 * <p><b>TEXT 型</b>：prompt 直推会话消息副本（assistant 角色），不跑 LLM 零 token。
 * <b>AGENT 型</b>：完整跑一轮简单聊天链路（{@link HiMateService#chat}，{@code forceSimpleChat}
 * 绕过意图分类——任务语义在创建时就由模型定过），用户/助手两条消息副本都落库。
 *
 * <p>无人值守纪律：AGENT 型执行期间会话级 HITL 策略临时强制 ask（后台跑任务不能挂确认卡等
 * 不会来的人），跑完恢复原策略；执行失败写 last_error 不抛出（调度线程必须活着）。
 * 消息副本落库失败只告警——任务状态（last_status）才是权威结果。
 */
@Component
public class CronDelivery {

    private static final Logger log = LoggerFactory.getLogger(CronDelivery.class);

    private final SessionMessageStore messageStore;
    private final HiMateService hiMateService;
    private final HitlPolicyService hitlPolicyService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public CronDelivery(SessionMessageStore messageStore,
                        @org.springframework.context.annotation.Lazy HiMateService hiMateService,
                        HitlPolicyService hitlPolicyService) {
        this.messageStore = messageStore;
        this.hiMateService = hiMateService;
        this.hitlPolicyService = hitlPolicyService;
    }

    /** 投递结果摘要（写 last_status/last_error 用）。 */
    public record Result(boolean ok, String error) {
        public static Result success() {
            return new Result(true, null);
        }
    }

    public Result deliver(CronJobStore.CronJob job) {
        Result r = "AGENT".equalsIgnoreCase(job.taskType()) ? deliverAgent(job) : deliverText(job);
        if (!r.ok()) {
            notifyFailure(job, r.error());
        }
        return r;
    }

    /** 失败通知落会话（易用性：失败不再只进日志和设置页，用户在会话里直接看见）。
     *  与评审 C2 不冲突——C2 消灭的是「孤儿用户气泡」，这里是独立的通知气泡。 */
    private void notifyFailure(CronJobStore.CronJob job, String error) {
        try {
            appendMessage(job.sessionId(), "assistant",
                    "⛔ 定时任务《" + job.name() + "》本轮失败：" + (error == null || error.isBlank() ? "原因未知" : error)
                            + "\n下次触发与运行记录见 设置 → 定时任务");
        } catch (Exception e) {
            log.warn("cron 失败通知落库失败: job={} error={}", job.id(), e.getMessage());
        }
    }

    /** TEXT 型：prompt 作为 assistant 消息直写会话副本。 */
    private Result deliverText(CronJobStore.CronJob job) {
        try {
            appendMessage(job.sessionId(), "assistant", job.prompt());
            return Result.success();
        } catch (Exception e) {
            log.warn("cron TEXT 投递失败: job={} error={}", job.id(), e.getMessage());
            return new Result(false, e.getMessage());
        }
    }

    /** AGENT 型：强制简单聊天链路跑一轮，落用户/助手消息副本；执行期 HITL 强制 ask。
     *  评审 C2：先跑 chat 再落副本——会话忙等失败时不残留无回复的孤儿用户气泡。 */
    private Result deliverAgent(CronJobStore.CronJob job) {
        HitlPolicyService.Policy previous = hitlPolicyService.policyOf(job.sessionId());
        try {
            hitlPolicyService.setPolicy(job.sessionId(), HitlPolicyService.ASK, null);
            String message = "【定时任务 · " + job.name() + "】\n" + job.prompt();
            ChatRequest request = new ChatRequest();
            request.setMessage(message);
            request.setSessionId(job.sessionId());
            request.setModelId(job.modelId());
            request.setForceSimpleChat(true);
            ChatResponse response = hiMateService.chat(request);
            if (response != null && "error".equals(response.getType())) {
                return new Result(false, response.getContent());
            }
            String answer = response == null ? "" : response.getContent();
            appendMessage(job.sessionId(), "user", message);
            appendMessage(job.sessionId(), "assistant",
                    answer == null || answer.isBlank() ? "（本轮定时任务没有产出可见回复）" : answer);
            if (answer == null || answer.isBlank()) {
                // Octop 同款语义：无可见输出视为失败——静默跑完的任务用户无从感知
                return new Result(false, "模型没有产出可见回复");
            }
            return Result.success();
        } catch (Exception e) {
            log.warn("cron AGENT 投递失败: job={} error={}", job.id(), e.getMessage());
            return new Result(false, e.getMessage());
        } finally {
            // 恢复原策略（用户在执行期间改过也以用户的最终改动为准兜底——这里写回的可能覆盖
            // 并发修改，单用户场景窗口极小，换取「绝不遗留强制 ask」的简单可靠）
            try {
                hitlPolicyService.setPolicy(job.sessionId(), previous.mode(),
                        previous.mode().equals(HitlPolicyService.ASK) ? null : previous.tools());
            } catch (Exception e) {
                log.warn("cron 执行后恢复 HITL 策略失败（保持强制 ask）: session={} error={}",
                        job.sessionId(), e.getMessage());
            }
        }
    }

    /** 往会话消息副本追加一条（load → append → save 全量覆盖语义下的小窗口并发可接受）。 */
    private void appendMessage(String sessionId, String role, String content) {
        List<Object> messages = messageStore.load(sessionId);
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("id", "cron-" + System.currentTimeMillis() + "-" + Thread.currentThread().getId());
        message.put("role", role);
        message.put("type", "text");
        message.put("content", content);
        message.put("timestamp", System.currentTimeMillis());
        message.put("source", "cron");
        messages.add(objectMapper.convertValue(message, Object.class));
        messageStore.save(sessionId, messages);
    }
}
