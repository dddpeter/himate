package top.dddpeter.himate.chat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.config.AgentTuningSettings;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.db.TodoStore;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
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
 *
 * <p>完成闸门（T4）：执行阶段的回合自然收尾时清单仍有未完成项就不算完，续跑一段
 * （{@link #evaluateGate}）；清单全部完成才算任务链收口。
 */
@Component
public class WorkStageService {

    private static final Logger log = LoggerFactory.getLogger(WorkStageService.class);

    public static final String AUTO = "auto";
    public static final String PLAN = "plan";
    public static final String EXECUTE = "execute";

    public static final String CONFIG_KEY_PREFIX = "chat.stage.";

    /** 清单条目的受阻标记（指引里约定的写法）：内容以此开头的条目视为已受阻停做，闸门不计入未完成。 */
    public static final String BLOCKED_MARK = "[受阻]";

    /** 受阻标记的容错写法：模型偶尔写成中文括号或近义词，同样认。 */
    private static final List<String> BLOCKED_MARKS = List.of(BLOCKED_MARK, "【受阻】", "[待定]", "[跳过]");

    /** 阶段快照，即 app_config 里的持久化载荷。gateCount / lastGateDigest：完成闸门已续跑段数与上次续跑时的清单摘要。 */
    public record Stage(String stage, String planPath, int gateCount, String lastGateDigest) {
        static final Stage AUTO_STAGE = new Stage(AUTO, null, 0, null);

        Stage(String stage, String planPath) {
            this(stage, planPath, 0, null);
        }

        boolean is(String expected) {
            return expected.equals(stage);
        }
    }

    /**
     * 完成闸门的判定：proceed = 续跑一段（message 即续跑消息）；blockReason 非空 = 不再续跑，
     * 提示用户并记 resume_blocker；两者皆无 = 闸门不适用，或清单已全部完成（正常收尾）。
     */
    public record GateDecision(boolean proceed, int unfinished, String message, String blockReason) {
        static final GateDecision IDLE = new GateDecision(false, 0, null, null);

        /** 无事可做：调用方按正常收尾处理，不发任何事件。 */
        public boolean idle() {
            return !proceed && blockReason == null;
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

    /**
     * 委派指引（吸收自 deepseek-harness 的子代理使用指引）。只说同批派发、不承诺并行：
     * 子代理工具调用在当前链路里是一条接一条执行的，同批派发省的是模型往返轮次。
     */
    static final String DELEGATION_GUIDANCE = "清单里相互独立、主要是阅读检索或成块实现的条目，在同一条回复里一起派给子代理"
            + "（Task / spawnReadonlyAgent / spawnWritableAgent），一次派完比逐条往返省轮次；"
            + "条目之间有依赖或要改同一处代码时不要同批派。"
            + "主线程留给需要上下文连续性的决策和最终集成，负责集成的一方要复核 diff 并跑相关测试。";

    /** 清单未做完就收尾的出口（执行阶段指引与闸门续跑消息共用同一句话）。 */
    static final String BLOCKED_EXIT = "剩余项需要我决定或确实受阻时，把该项内容改写为以「" + BLOCKED_MARK
            + "」开头的说明（或从清单删除）再收尾。";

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

    /** 计划获批，进入执行阶段（完成闸门计数从零起）。 */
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
                + "完成并验证后标 completed。\n" + DELEGATION_GUIDANCE + "\n" + BLOCKED_EXIT;
    }

    /**
     * 完成闸门（回合自然收尾时调用）：执行阶段且当前批清单仍有未完成项 → 续跑一段。三条停手线：
     * 续跑上限设为 0（只提示）、同任务链续跑段数达上限、清单与上次续跑时完全相同（无进展）。
     * 清单全部完成即任务链收口，阶段回到 auto。
     *
     * @param items      会话当前批清单
     * @param gateEnabled 闸门开关
     * @param maxGate    每条任务链最多续跑段数
     */
    public GateDecision evaluateGate(String sessionId, List<TodoStore.TodoItem> items,
                                     boolean gateEnabled, int maxGate) {
        Stage stage = stageOf(sessionId);
        if (!stage.is(EXECUTE)) {
            return GateDecision.IDLE;
        }
        List<TodoStore.TodoItem> safe = items == null ? List.of() : items;
        int unfinished = countUnfinished(safe);
        if (unfinished == 0) {
            log.info("清单已全部完成，任务链收口: sessionId={}", sessionId);
            reset(sessionId);
            return GateDecision.IDLE;
        }
        if (!gateEnabled) {
            return GateDecision.IDLE;
        }
        String reason = null;
        if (maxGate <= 0) {
            reason = "完成闸门续跑段数设为 0，只提示不续跑";
        } else if (stage.gateCount() >= maxGate) {
            reason = "完成闸门已续跑 " + stage.gateCount() + " 段达上限，停手交人工";
        } else if (digestOf(safe).equals(stage.lastGateDigest())) {
            reason = "清单连续两段无进展，停手交人工";
        }
        if (reason != null) {
            log.warn("完成闸门停手: sessionId={} reason={} unfinished={}", sessionId, reason, unfinished);
            return new GateDecision(false, unfinished, null, reason);
        }
        save(sessionId, new Stage(EXECUTE, stage.planPath(), stage.gateCount() + 1, digestOf(safe)));
        log.info("完成闸门续跑第 {} 段: sessionId={} unfinished={}",
                stage.gateCount() + 1, sessionId, unfinished);
        return new GateDecision(true, unfinished, gateMessage(unfinished, safe), null);
    }

    /** 未完成条数：未 completed、未被移除、且内容不以受阻标记开头的条目。 */
    static int countUnfinished(List<TodoStore.TodoItem> items) {
        int n = 0;
        for (TodoStore.TodoItem it : items) {
            if (isUnfinished(it)) {
                n++;
            }
        }
        return n;
    }

    static boolean isUnfinished(TodoStore.TodoItem it) {
        if (it == null || "completed".equals(it.status()) || it.removedAt() != null || it.closedAt() != null) {
            return false;
        }
        String content = it.content() == null ? "" : it.content().strip();
        if (content.isEmpty()) {
            return false;
        }
        for (String mark : BLOCKED_MARKS) {
            if (content.startsWith(mark)) {
                return false;
            }
        }
        return true;
    }

    /** 清单摘要（id + 状态 + 内容）：两次闸门之间摘要不变即无进展。 */
    static String digestOf(List<TodoStore.TodoItem> items) {
        StringBuilder sb = new StringBuilder();
        for (TodoStore.TodoItem it : items) {
            sb.append(it.id()).append('|').append(it.status()).append('|').append(it.content()).append('\n');
        }
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(sb.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d, 0, 12);
        } catch (java.security.NoSuchAlgorithmException e) {
            return Integer.toHexString(sb.toString().hashCode());
        }
    }

    /** 续跑消息（以「继续当前任务」开头，服务端据此识别为续跑段并继承任务链）。 */
    static String gateMessage(int unfinished, List<TodoStore.TodoItem> items) {
        List<String> first = new ArrayList<>();
        for (TodoStore.TodoItem it : items) {
            if (!isUnfinished(it) || first.size() >= 3) {
                continue;
            }
            String content = it.content().strip();
            String brief = content.length() > 60 ? content.substring(0, 60) + "…" : content;
            first.add("in_progress".equals(it.status()) ? "（进行中）" + brief : brief);
        }
        return "继续当前任务。任务清单还有 " + unfinished + " 项未完成：" + String.join("；", first)
                + (unfinished > first.size() ? " 等" : "") + "。继续执行并逐项更新清单。" + BLOCKED_EXIT;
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
