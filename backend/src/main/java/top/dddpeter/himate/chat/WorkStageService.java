package top.dddpeter.himate.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.config.AgentTuningSettings;
import top.dddpeter.himate.db.SessionMetaStore;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 回合级工作阶段（PLAN-AUTO-PLAN-EXECUTE T1）：auto（默认）/ plan（规划中，写类工具关闭）/
 * execute（按已批准的计划执行）。
 *
 * <p>与 {@link ChatModeService}（会话粘滞的对话模式，由人切）正交：阶段属于<b>任务链</b>——
 * 规则判定复杂任务或模型调用 submitPlan 进入，任务结束回到 auto。状态存 app_config
 * {@code chat.stage.<sessionId>}，进程内缓存，重启后仍在。工具面不重建：各写类工具调用时读当前阶段
 * （{@link #planDenial}），每轮请求随出站 system 注入当前阶段的指引（{@link #promptSection}）。
 *
 * <p>规划阶段跨回合保持——模型规划中途问用户问题，用户回答后接着规划，不被当成新任务重置；
 * 计划获批、用户明说跳过，或规划回合没问问题就收尾（视为放弃）才退出。
 */
@Component
public class WorkStageService {

    private static final Logger log = LoggerFactory.getLogger(WorkStageService.class);

    public static final String AUTO = "auto";
    public static final String PLAN = "plan";
    public static final String EXECUTE = "execute";

    public static final String CONFIG_KEY_PREFIX = "chat.stage.";

    /** 阶段快照，即 app_config 里的持久化载荷。 */
    public record Stage(String stage, String planPath) {
        static final Stage AUTO_STAGE = new Stage(AUTO, null);

        boolean is(String expected) {
            return expected.equals(stage);
        }
    }

    /** 规划阶段指引（每轮随出站请求注入 system）。 */
    static final String PLAN_GUIDANCE = """
            【规划阶段】本任务先规划后执行。写类工具（写文件、执行命令、可写子代理）在计划批准前不可用。
            先用只读工具把必要事实查清——代码在哪、现有行为如何，自己查，不要问用户；只有该用户拍板的选择才问。
            查清后调用 submitPlan 提交计划：以 # 标题开头的 Markdown，写明目标与验收标准、
            按子系统分组的改动、接口与数据流变化、边界与失败处理、测试，末尾一份 `- [ ]` 执行清单。
            计划要做到别人照着做不需要再做设计决定。
            如果这本来就是琐碎任务，提交一份只含 1–2 条清单的简短计划即可。""";

    /** auto 阶段的轻引导（只在自由执行模式下注入）。 */
    static final String AUTO_HINT = "【动手前先掂量】会改动多处、步骤在 3 步以上或需求有歧义时，"
            + "先只读调研并调用 submitPlan 提交计划再动手；琐碎任务直接做。";

    private final SessionMetaStore store;
    private final ChatModeService chatModeService;
    private final AgentTuningSettings tuningSettings;
    private final ObjectMapper json;

    /** 进程内缓存：工具调用高频读走内存；缺省时从库里读。 */
    private final ConcurrentHashMap<String, Stage> cache = new ConcurrentHashMap<>();

    public WorkStageService(SessionMetaStore store, ChatModeService chatModeService,
                            AgentTuningSettings tuningSettings, ObjectMapper json) {
        this.store = store;
        this.chatModeService = chatModeService;
        this.tuningSettings = tuningSettings;
        this.json = json;
    }

    /** 会话当前阶段（未知/读取失败回落 auto）。 */
    public Stage stageOf(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Stage.AUTO_STAGE;
        }
        return cache.computeIfAbsent(sessionId, this::load);
    }

    /**
     * 回合开工：新任务消息重置后跑规则判定，续跑段（「继续」/带段号）继承上一段。
     * 规划阶段保持不变，直到计划获批或用户明说跳过。
     */
    public Stage beginTurn(String sessionId, String userMessage, boolean resumeLike) {
        if (sessionId == null || sessionId.isBlank()) {
            return Stage.AUTO_STAGE;
        }
        String message = userMessage == null ? "" : userMessage.strip();
        if (PlanFirstHeuristic.skipPlanRequested(message)) {
            return reset(sessionId);
        }
        Stage current = stageOf(sessionId);
        if (current.is(PLAN) || resumeLike) {
            return current;
        }
        Stage fresh = reset(sessionId);
        // 用户选了 ask/plan 档时不插手：那两档有自己的只读约束与计划输出方式
        boolean freeMode = chatModeService == null || !chatModeService.readOnly(sessionId);
        if (tuningSettings.planAutoFirstEnabled() && freeMode && PlanFirstHeuristic.shouldPlanFirst(message)) {
            fresh = new Stage(PLAN, null);
            save(sessionId, fresh);
            log.info("规则判定先规划后执行: sessionId={} reason={}",
                    sessionId, PlanFirstHeuristic.reason(message));
        }
        return fresh;
    }

    /**
     * 规划阶段回合收口：模型没调 submitPlan 就结束——在向用户提问则保持规划阶段等回答，
     * 否则视为放弃规划，回到 auto（否则会话会被永久卡在规划阶段）。
     */
    public void settlePlanTurn(String sessionId, String assistantText) {
        if (sessionId == null || !stageOf(sessionId).is(PLAN)) {
            return;
        }
        String text = assistantText == null ? "" : assistantText.strip();
        if (keepPlanning(text)) {
            log.info("规划回合在等用户回答，保持规划阶段: sessionId={}", sessionId);
            return;
        }
        log.info("规划回合未提交计划即收尾，回到自由执行: sessionId={}", sessionId);
        reset(sessionId);
    }

    /** 纯函数：收尾文本以问号结束视为在向用户提问。 */
    static boolean keepPlanning(String assistantText) {
        return assistantText.endsWith("？") || assistantText.endsWith("?");
    }

    /**
     * 规划阶段对写操作的拒绝文案；不在规划阶段返回 null（调用方继续走只读档判定）。
     */
    public String planDenial(String sessionId, String toolBrief) {
        if (sessionId == null || !stageOf(sessionId).is(PLAN)) {
            return null;
        }
        return "当前处于规划阶段，写操作暂不可用（被拦操作：" + toolBrief + "）。"
                + "请先用只读工具完成调研，调用 submitPlan 提交计划，计划批准后即可执行。"
                + "若这本来就是琐碎任务，提交一份只含 1–2 条清单的简短计划即可。";
    }

    /** 计划获批，进入执行阶段。 */
    public void enterExecute(String sessionId, String planPath) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        save(sessionId, new Stage(EXECUTE, planPath));
    }

    /** 回到 auto（任务链结束 / 用户跳过规划 / 规划被放弃）。 */
    public Stage reset(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Stage.AUTO_STAGE;
        }
        save(sessionId, Stage.AUTO_STAGE);
        return Stage.AUTO_STAGE;
    }

    /**
     * 每轮注入的阶段指引：规划/执行阶段整段注入，auto 阶段在自由执行模式下给一句轻引导。
     *
     * @return 指引文本；无需注入返回空串（调用方零噪音）
     */
    public String promptSection(String sessionId, boolean freeMode) {
        Stage stage = stageOf(sessionId);
        if (stage.is(PLAN)) {
            return PLAN_GUIDANCE;
        }
        if (stage.is(EXECUTE)) {
            return executeGuidance(stage.planPath());
        }
        return freeMode ? AUTO_HINT : "";
    }

    /** 执行阶段指引（纯函数，文案集中便于调整）。 */
    static String executeGuidance(String planPath) {
        String where = planPath == null || planPath.isBlank() ? "（本次提交的计划）" : planPath;
        return "【执行计划】" + where + "（已批准）。按清单逐项执行：开工标 in_progress，"
                + "完成并验证后标 completed。\n"
                + "剩余项需要用户决定或确实受阻时，在清单里改写该项说明原因，再收尾。";
    }

    private Stage load(String sessionId) {
        try {
            String raw = store.getConfig(CONFIG_KEY_PREFIX + sessionId);
            if (raw == null || raw.isBlank()) {
                return Stage.AUTO_STAGE;
            }
            Stage stage = json.readValue(raw, Stage.class);
            return stage == null || stage.stage() == null ? Stage.AUTO_STAGE : stage;
        } catch (Exception e) {
            return Stage.AUTO_STAGE;
        }
    }

    private void save(String sessionId, Stage stage) {
        cache.put(sessionId, stage);
        try {
            store.putConfig(CONFIG_KEY_PREFIX + sessionId, json.writeValueAsString(stage));
        } catch (Exception e) {
            log.warn("工作阶段落盘失败（忽略）: sessionId={} {}", sessionId, e.getMessage());
        }
    }
}
