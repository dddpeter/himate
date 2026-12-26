package top.dddpeter.himate.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.AgentTurnStore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本地命令的确认交互（PLAN-V3 R5 第二层）。
 *
 * <p>工作方式：工具线程发起 {@link #await(String, long)} 并阻塞；管理界面「本地工具」标签页
 * 轮询 {@link #pending()} 看到指令后用 {@link #settle(String, boolean)} 放行或拒绝。
 * 超时（默认 120s，可配 {@code AGENT_SHELL_CONFIRM_TIMEOUT}）自动拒绝，避免永久挂住对话线程。
 *
 * <p>状态机：pending → approved / rejected / expired。每次确认只对一条命令生效（一次性）。
 *
 * <p><b>免重复确认（2026-12-11，去死环化）</b>：确认反复超时拒绝对 agent 是死循环温床
 * （改 pom.xml/脚本这类高频敏感操作每轮弹卡烧 60s+）。两级放行记忆，均只在本进程内存：
 * <ul>
 * <li><b>会话级放行集</b>：确认项带 grantKey（如 {@code write_file:D:/x/package.json}）时，
 * 用户放行一次即记录，同会话同类同路径后续确认直接放行（删会话时清理）；</li>
 * <li><b>回合通行证</b>：用户点「本轮全部放行」后，本回合该会话所有确认自动放行
 * （已挂起的 pending 一并放行，新确认不再推卡），回合结束清理——新回合重新弹卡。</li>
 * </ul>
 *
 * <p><b>审批落盘（审计性质）</b>：调用方带 sessionId 时，审批记录写入活跃回合
 * （{@code agent_turns.approvals_json}），回合状态随之 AWAITING_APPROVAL ↔ RUNNING 流转。
 * 只是记录，不改变授权语义：不做任何自动放行，重启后未决审批一律由启动对账置 EXPIRED，
 * 不跨进程携带授权（默认拒绝姿态不变）。落盘失败静默，绝不影响工具执行主链路。
 */
@Component
public class ShellConfirmService {

    private static final Logger log = LoggerFactory.getLogger(ShellConfirmService.class);

    /** 一次待确认请求。 */
    public static final class Pending {
        private final String id;
        private final String command;
        /** 给人看的操作说明（如「写入文件 xxx」）；命令类确认与 command 相同。 */
        private final String description;
        /** 操作类别：shell / write_file / edit_file（界面据此选择图标与文案）。 */
        private final String kind;
        /** 发起确认的会话（审批落盘用）；null = 同步路径等无会话上下文，不落盘。 */
        private final String sessionId;
        /** 会话级放行键（如 {@code write_file:路径}）；null = 不参与会话级免重复确认。 */
        private final String grantKey;
        private final long createdAt;
        private final CountDownLatch latch = new CountDownLatch(1);
        private volatile Boolean approved; // true=放行 false=拒绝 null=待定
        private volatile boolean expired;
        /** 确认截止时刻（epoch ms，0=未登记）；{@link #pending()} 据此暴露剩余秒数。 */
        private volatile long deadlineAt;

        Pending(String id, String command, String description, String kind, String sessionId, String grantKey) {
            this.id = id;
            this.command = command;
            this.description = description == null || description.isBlank() ? command : description;
            this.kind = kind == null || kind.isBlank() ? "shell" : kind;
            this.sessionId = sessionId;
            this.grantKey = grantKey;
            this.createdAt = System.currentTimeMillis();
        }

        public String id() {
            return id;
        }

        public String command() {
            return command;
        }

        public String description() {
            return description;
        }

        public String kind() {
            return kind;
        }

        public String sessionId() {
            return sessionId;
        }

        public String grantKey() {
            return grantKey;
        }

        public long createdAt() {
            return createdAt;
        }

        public long deadlineAt() {
            return deadlineAt;
        }

        public String state() {
            if (approved == null) {
                return expired ? "expired" : "pending";
            }
            return approved ? "approved" : "rejected";
        }
    }

    private final AtomicInteger seq = new AtomicInteger();
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    /** 会话级放行集：sessionId → 已放行的 grantKey 集合（删会话时清理）。 */
    private final Map<String, Set<String>> sessionGrants = new ConcurrentHashMap<>();
    /** 回合通行证：sessionId → 放行时刻（回合结束清理，新回合重新弹卡）。 */
    private final Map<String, Long> roundGrants = new ConcurrentHashMap<>();
    /** 回合持久化（null = 不落盘：纯内存模式的单测/特殊装配）。 */
    private final AgentTurnStore turnStore;

    public ShellConfirmService(AgentTurnStore turnStore) {
        this.turnStore = turnStore;
    }


    /** 登记一条待确认命令，返回确认 id（无会话上下文，不落盘）。 */
    public String request(String command) {
        return request(null, command, null, "shell");
    }

    /** 登记一条待确认操作（文件写入等非命令类），无会话上下文不落盘。 */
    public String request(String command, String description, String kind) {
        return request(null, command, description, kind);
    }

    /** 登记一条待确认操作（带会话上下文）。返回的 id 用于 {@link #await} 阻塞等待，
     * 以及界面回执 {@link #settle}。有活跃回合时同步写审批记录并置 AWAITING_APPROVAL。 */
    public String request(String sessionId, String command, String description, String kind) {
        return request(sessionId, command, description, kind, null);
    }

    /** 同上，另带会话级放行键：本次放行后同会话同键的后续确认免重复弹卡。 */
    public String request(String sessionId, String command, String description, String kind, String grantKey) {
        String id = "sh-" + System.currentTimeMillis() + "-" + seq.incrementAndGet();
        Pending p = new Pending(id, command, description, kind, sessionId, grantKey);
        // 先入表再通知：界面拿到 id 时一定能查到，不会出现「确认项不存在」
        pending.put(id, p);
        log.info("本地操作待确认: id={} kind={} description={}", id, p.kind(), p.description());
        persistRequest(p);
        // 子代理自动放行：主会话正阻塞在 Task 上等子代理，用户看不到这张卡也无从回执，
        // 干等确认超时（120s）等于白派。子代理线程直接批准，但落审计可追溯。
        if (top.dddpeter.himate.agent.scout.WorkerAutoApprove.active()) {
            p.approved = Boolean.TRUE;
            p.latch.countDown();
            persistSettle(p, AgentTurnStore.APPROVAL_APPROVED);
            log.info("子代理自动放行（主会话阻塞中无法回执确认卡）: id={} kind={} session={}",
                    id, p.kind(), sessionId);
        }
        return id;
    }

    /** 按 id 查待确认项（流式链路推确认卡时取描述用）；不存在返回 null。 */
    public Pending get(String id) {
        return pending.get(id);
    }

    /** 等待确认；true=放行，false=拒绝/超时/不存在。 */
    public boolean await(String id, long timeoutSeconds) {
        return await(id, timeoutSeconds, null);
    }

    /**
     * 等待确认（带停止检查点）。
     *
     * @param stopSessionId 停止信号所属会话；非 null 时等待循环内每秒查一次停止信号，
     *                      命中即提前返回 false——否则用户点「停止」后，子代理还要干等到
     *                      确认超时（最长 120s）才动，期间一直占着可写并发位
     */
    public boolean await(String id, long timeoutSeconds, String stopSessionId) {
        Pending p = pending.get(id);
        if (p == null) {
            return false;
        }
        try {
            long deadline = System.currentTimeMillis() + Math.max(1, timeoutSeconds) * 1000L;
            p.deadlineAt = deadline;
            boolean ok;
            if (stopSessionId == null) {
                ok = p.latch.await(Math.max(1, timeoutSeconds), TimeUnit.SECONDS);
            } else {
                // 分段等待：每秒醒一次查停止信号（ latch 一次性等待期间无法响应停止）
                ok = false;
                while (System.currentTimeMillis() < deadline) {
                    top.dddpeter.himate.tools.StopCheck.throwIfStopped(stopSessionId);
                    long remain = deadline - System.currentTimeMillis();
                    if (remain <= 0) {
                        break;
                    }
                    if (p.latch.await(Math.min(1000L, remain), TimeUnit.MILLISECONDS)) {
                        ok = true;
                        break;
                    }
                }
            }
            if (!ok) {
                // 超时与回执同时到达的竞态：以回执为准做最后一次重查——
                // 回执已到（approved 已定）就尊重回执，不能把 UI 显示已批准的命令悄悄拒掉
                if (Boolean.TRUE.equals(p.approved)) {
                    log.info("本地命令确认超时但回执已到，以回执为准放行: id={}", id);
                    return true;
                }
                p.expired = true;
                persistSettle(p, AgentTurnStore.APPROVAL_EXPIRED);
                log.info("本地命令确认超时自动拒绝: id={}", id);
            }
            return ok && Boolean.TRUE.equals(p.approved);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            pending.remove(id);
        }
    }

    /** 界面回执：放行或拒绝某条待确认命令。已超时自动拒绝的条目不再生效（返回 false，UI 如实提示）。 */
    public boolean settle(String id, boolean approve) {
        Pending p = pending.get(id);
        if (p == null || p.expired) {
            return false;
        }
        p.approved = approve;
        p.latch.countDown();
        log.info("本地命令确认回执: id={} approve={}", id, approve);
        persistSettle(p, approve ? AgentTurnStore.APPROVAL_APPROVED : AgentTurnStore.APPROVAL_REJECTED);
        // A：放行且带会话级放行键 → 记入放行集，同会话同键后续确认免重复弹卡
        if (approve && p.grantKey() != null && p.sessionId() != null) {
            sessionGrants.computeIfAbsent(p.sessionId(), k -> ConcurrentHashMap.newKeySet()).add(p.grantKey());
        }
        return true;
    }

    /** 会话级放行集里是否已有该键。 */
    public boolean hasGrant(String sessionId, String grantKey) {
        Set<String> keys = sessionId == null || grantKey == null ? null : sessionGrants.get(sessionId);
        return keys != null && keys.contains(grantKey);
    }

    /** 本回合内该会话是否已拿到「全部放行」通行证。 */
    public boolean roundAllowAll(String sessionId) {
        return sessionId != null && roundGrants.containsKey(sessionId);
    }

    /** 回合结束/停止时清理通行证：新回合重新弹卡（会话级放行集不受影响）。 */
    public void clearRoundGrant(String sessionId) {
        if (sessionId != null) {
            roundGrants.remove(sessionId);
        }
    }

    /**
     * 「本轮全部放行」：发通行证 + 把该会话当前挂着的所有 pending 一并放行
     * （它们已在线程里 await，不显式回执会各自等到超时被拒）。返回放行条数。
     */
    public int grantRound(String sessionId) {
        if (sessionId == null) {
            return 0;
        }
        roundGrants.put(sessionId, System.currentTimeMillis());
        int n = 0;
        // 快照遍历，避免并发修改 pending 导致遗漏
        List<Pending> snapshot = new ArrayList<>(pending.values());
        for (Pending p : snapshot) {
            if (sessionId.equals(p.sessionId()) && p.approved == null && !p.expired) {
                p.approved = true;
                p.latch.countDown();
                persistSettle(p, AgentTurnStore.APPROVAL_APPROVED);
                n++;
            }
        }
        log.info("本轮全部放行: session={} settled={}", sessionId, n);
        return n;
    }

    /** 界面「本轮全部放行」回执：按确认 id 发放通行证（sessionId 取自该确认项）。 */
    public boolean settleWithRound(String id) {
        Pending p = pending.get(id);
        if (p == null || p.expired) {
            return false;
        }
        if (p.sessionId() == null) {
            return settle(id, true); // 无会话上下文：退化为单条放行
        }
        grantRound(p.sessionId()); // 含本条在内的同会话 pending 一并放行
        return !p.expired;
    }

    /** 当前待确认列表（界面轮询用）。 */
    public List<Map<String, Object>> pending() {
        long now = System.currentTimeMillis();
        for (Pending p : pending.values()) {
            // 截止已过但等待线程没醒（停止/中断竞态）：对账时按已过期处理并清理，UI 不再挂着可点
            if (p.deadlineAt > 0 && now > p.deadlineAt && p.approved == null && !p.expired) {
                p.expired = true;
                p.latch.countDown(); // 叫醒等待线程让它自己走 finally 收尾（不在此处 remove，避免线程醒来拿不到 p）
                log.info("本地命令确认截止已过（等待线程未醒），对账标记过期: id={}", p.id());
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Pending p : pending.values()) {
            out.add(toMap(p));
        }
        return out;
    }

    /** 会话仍在等待回执的确认项（断线重连补发确认卡用）：按 createdAt 升序，最早在前。 */
    public List<Map<String, Object>> pendingFor(String sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Pending p : pending.values()) {
            if (sessionId.equals(p.sessionId()) && "pending".equals(p.state())) {
                out.add(toMap(p));
            }
        }
        // ConcurrentHashMap 遍历顺序不保证「最早」；文本回执取 get(0) 当最早一条，须显式排序（2026-12-26 项 3）
        out.sort(java.util.Comparator.comparingLong(m -> (Long) m.get("createdAt")));
        return out;
    }

    /** 确认项快照（含 sessionId——前端据此把服务端待确认列表归到对应会话）。 */
    private static Map<String, Object> toMap(Pending p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.id());
        m.put("command", p.command());
        m.put("description", p.description());
        m.put("kind", p.kind());
        m.put("sessionId", p.sessionId());
        m.put("createdAt", p.createdAt());
        m.put("state", p.state());
        m.put("deadlineAt", p.deadlineAt());
        return m;
    }

    /** 测试/停止时清理所有待确认项（拒绝放行，避免线程悬挂；不落盘——对账统一置 EXPIRED）。 */
    public void cancelAll() {
        pending.values().forEach(p -> {
            p.approved = false;
            p.latch.countDown();
        });
        pending.clear();
        // 回合级通行证随停止一并作废；会话级放行集跨回合保留，删会话时才清
        roundGrants.clear();
    }

    /** 删除会话时的放行记忆清理（会话级放行集 + 回合通行证）。 */
    public void clearSession(String sessionId) {
        if (sessionId != null) {
            sessionGrants.remove(sessionId);
            roundGrants.remove(sessionId);
        }
    }

    // ==================== 审批落盘（静默降级） ====================

    /** 登记即落盘：找到活跃回合 → 追加 PENDING 审批 + 回合置 AWAITING_APPROVAL。 */
    private void persistRequest(Pending p) {
        if (p.sessionId() == null || turnStore == null) {
            return;
        }
        try {
            AgentTurnStore.AgentTurn turn = turnStore.findActiveBySession(p.sessionId());
            if (turn == null) {
                return; // 同步路径 / 无回合链路：零成本放行
            }
            turnStore.appendApproval(turn.id(), p.id(), p.kind(), p.description());
            turnStore.markAwaitingApproval(turn.id());
        } catch (Exception e) {
            log.debug("审批登记落盘失败（忽略）: id={} error={}", p.id(), e.getMessage());
        }
    }

    /** 尘埃落定即落盘：改审批状态 + 回合回 RUNNING（仅在确实匹配到 PENDING 审批时；无匹配不翻转）。 */
    private void persistSettle(Pending p, String approvalState) {
        if (p.sessionId() == null || turnStore == null) {
            return;
        }
        try {
            boolean matched = turnStore.settleApproval(p.sessionId(), p.id(), approvalState);
            if (!matched) {
                return; // 无匹配（如已被对账置 EXPIRED/重复回执）：回合状态不该被这次回执动
            }
            AgentTurnStore.AgentTurn turn = turnStore.findActiveBySession(p.sessionId());
            if (turn != null) {
                turnStore.markRunning(turn.id());
            }
        } catch (Exception e) {
            log.debug("审批回执落盘失败（忽略）: id={} state={} error={}", p.id(), approvalState, e.getMessage());
        }
    }
}
