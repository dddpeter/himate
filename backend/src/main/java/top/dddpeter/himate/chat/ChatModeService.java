package top.dddpeter.himate.chat;

import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.SessionMetaStore;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话级对话模式（PLAN-CAPABILITY-UPGRADES 二）：ask（只答不干）/ plan（只出计划）/ craft（默认，自由执行）。
 *
 * <p>与 HITL（执行审批）正交：模式收窄的是<b>能力面</b>——ask/plan 档写类工具直接拒绝、
 * 烧资源的意图分流（生图）降级，而不是给操作挂确认卡。粘滞值存 app_config
 * {@code chat.mode.<sessionId>}（{@link SessionMetaStore}），请求可带本轮显式值并写回粘滞。
 *
 * <p>工具面按「始终注册 + 调用时读当前值」的项目惯例在工具内部拦（{@link #readOnly}），
 * 不重建 assistant 缓存；system 提示由 {@code AssistantRegistry.baseTransformers} 每轮注入。
 * 会话删除后残留的 mode 键无害（单行 KV），不做级联清理。
 */
@Component
public class ChatModeService {

    public static final String CRAFT = "craft";
    public static final String ASK = "ask";
    public static final String PLAN = "plan";

    public static final Set<String> MODES = Set.of(ASK, PLAN, CRAFT);

    public static final String CONFIG_KEY_PREFIX = "chat.mode.";

    /** 只读模式下写类工具收到的统一拒绝文案（引导模型向用户说明而非换路子绕过）。 */
    public static final String READ_ONLY_DENIAL =
            "当前会话处于只读模式（%s），不能执行写操作。请直接向用户回答或给出计划，不要尝试用其他方式达成同一件事；"
                    + "需要执行时请用户把对话模式切回「自由执行」（craft）。";

    private final SessionMetaStore store;

    /** 进程内缓存：每次请求入口刷新，工具调用高频读走内存。 */
    private final ConcurrentHashMap<String, String> cache = new ConcurrentHashMap<>();

    /**
     * 本回合模式快照（sessionId → 回合开工时的模式）：回合收口判定用。
     * 粘滞值在回合中途可能被改（用户切档），收口读粘滞值会把「plan 档回合」判成 craft
     * 导致计划不落盘（或反之）——快照按回合开工时锁定，与实际能力面一致。
     */
    private final ConcurrentHashMap<String, String> turnModes = new ConcurrentHashMap<>();

    public ChatModeService(SessionMetaStore store) {
        this.store = store;
    }

    /** 会话当前模式（未知/非法值回落 craft；查询失败按 craft 放行——模式只在出问题时收紧）。 */
    public String modeOf(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return CRAFT;
        }
        return cache.computeIfAbsent(sessionId, id -> {
            try {
                String stored = store.getConfig(CONFIG_KEY_PREFIX + id);
                return MODES.contains(stored) ? stored : CRAFT;
            } catch (Exception e) {
                return CRAFT;
            }
        });
    }

    /** 是否只读档（ask/plan）：写类工具与烧资源意图据此拦截。 */
    public boolean readOnly(String sessionId) {
        return !CRAFT.equals(modeOf(sessionId));
    }

    /**
     * 设置会话粘滞模式并持久化；null/空白=清除回 craft。非法值抛 IllegalArgumentException。
     *
     * @return 归一化后的模式
     */
    public String setMode(String sessionId, String mode) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId 不能为空");
        }
        String normalized;
        if (mode == null || mode.isBlank()) {
            normalized = CRAFT;
        } else {
            normalized = mode.trim().toLowerCase();
            if (!MODES.contains(normalized)) {
                throw new IllegalArgumentException("非法对话模式：" + mode + "（可选 ask/plan/craft）");
            }
        }
        store.putConfig(CONFIG_KEY_PREFIX + sessionId, normalized);
        cache.put(sessionId, normalized);
        return normalized;
    }

    /**
     * 锁定本回合模式快照（回合开工时调用）：收口判定用本回合实际生效的模式，
     * 不受回合中途用户切档影响。无快照时回落当前粘滞值。
     */
    public void lockTurnMode(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        turnModes.put(sessionId, modeOf(sessionId));
    }

    /** 本回合模式快照（回合收口时读）；无快照回落当前粘滞值。 */
    public String turnModeOf(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return CRAFT;
        }
        String snap = turnModes.get(sessionId);
        return snap != null ? snap : modeOf(sessionId);
    }

    /** 清本回合模式快照（回合收尾调用；幂等）。 */
    public void clearTurnMode(String sessionId) {
        if (sessionId != null) {
            turnModes.remove(sessionId);
        }
    }

    /** 供写类工具调用的拒绝文案（带模式名，便于模型向用户解释）。 */
    public String denial(String sessionId, String toolBrief) {
        return READ_ONLY_DENIAL.formatted(modeOf(sessionId)) + "（被拦操作：" + toolBrief + "）";
    }
}
