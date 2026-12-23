package top.dddpeter.himate.db;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Agent 回合（一次流式回复）的 SQLite 持久化（{@code agent_turns} 表）。
 *
 * <p>设计来源是 Agents-Flex 的 durable Agent runtime 调研（2026-12）：回合状态机 + 挂起记录落盘。
 * 本仓库取最小版：回合生命周期（RUNNING → AWAITING_APPROVAL → RUNNING → … → 终态）、
 * 轮次数、未完成工具调用（pending_tools_json）、审批记录（approvals_json）。
 * 记忆窗口本身已由 {@code FileChatMemoryStore} 实时落盘，本表补的是「回合边界 + 审批状态」，
 * 为将来跨重启续跑预留数据（本轮不做续跑）。
 *
 * <p><b>容错哲学</b>：日志性质——所有写操作失败只记 warn 不抛（绝不影响聊天主链路）；
 * 唯一抛出的是 id 校验（{@link IllegalArgumentException}，供 controller 转 400）。
 * 写失败后行不存在，后续更新按 0 行匹配自然空转。
 *
 * <p><b>单向终态</b>：{@link #finishTurn} 只允许 RUNNING / AWAITING_APPROVAL 流转到终态，
 * 迟到的兜底收尾不会覆盖已写入的 FAILED。
 *
 * <p><b>并发</b>：单进程 + 会话锁串行回合，无需乐观锁；pending/approvals 的
 * 读-改-写用内部锁串行化（settle 来自 HTTP 线程，await 超时来自工具线程）。
 */
@Component
public class AgentTurnStore {

    private static final Logger log = LoggerFactory.getLogger(AgentTurnStore.class);

    /** 回合状态：活跃 = RUNNING / AWAITING_APPROVAL；终态 = COMPLETED / FAILED / INTERRUPTED。 */
    public static final String RUNNING = "RUNNING";
    public static final String AWAITING_APPROVAL = "AWAITING_APPROVAL";
    public static final String COMPLETED = "COMPLETED";
    public static final String FAILED = "FAILED";
    public static final String INTERRUPTED = "INTERRUPTED";

    /** 审批记录状态。 */
    public static final String APPROVAL_PENDING = "PENDING";
    public static final String APPROVAL_APPROVED = "APPROVED";
    public static final String APPROVAL_REJECTED = "REJECTED";
    public static final String APPROVAL_EXPIRED = "EXPIRED";

    /** 字段长度钳制。 */
    public static final int MAX_USER_MESSAGE = 8000;
    public static final int MAX_ERROR = 500;
    public static final int MAX_TOOL_JSON = 2000;
    /** 任务链目标钳制：进 task_goal 列与锚点注入的都已是截后文本（原始消息可达 8000，锚点别超重）。 */
    public static final int MAX_TASK_GOAL = 2000;
    /** 单回合 pending 工具数上限（防御性：正常远小于此）。 */
    private static final int MAX_PENDING = 16;
    /** 终态回合保留条数（环形修剪）。 */
    private static final int KEEP_TERMINAL = 500;
    /** 续跑继承目标的时效窗：超过则视为新任务（隔天的「继续」不该继承昨天的目标）。 */
    static final long GOAL_INHERIT_WINDOW_MS = 30 * 60 * 1000L;

    /** 一次尚未收到结果的工具调用。 */
    public record PendingTool(String id, String name, String arguments) {
    }

    /** 一条工具审批记录（状态机 PENDING → APPROVED / REJECTED / EXPIRED）。 */
    public record Approval(String confirmId, String kind, String description,
                           String state, long requestedAt, long settledAt) {
    }

    /** 一个回合的完整状态（JSON 列已解析；解析失败降级为空清单）。 */
    public record AgentTurn(String id, String sessionId, String status, int rounds, String userMessage,
                            String taskGoal, String family, List<PendingTool> pendingTools,
                            List<Approval> approvals, String error, long createdAt, long updatedAt,
                            String resumeBlocker) {

        public boolean isActive() {
            return RUNNING.equals(status) || AWAITING_APPROVAL.equals(status);
        }
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    /** pending/approvals 读-改-写的串行锁（见类注「并发」）。 */
    private final Object jsonLock = new Object();

    public AgentTurnStore(JdbcTemplate appJdbcTemplate, ObjectMapper json) {
        this.jdbc = appJdbcTemplate;
        this.json = json;
    }

    // ==================== 写入（全部吞异常） ====================

    /**
     * 开启一个回合（RUNNING）。返回回合 id；插入失败也返回 id（后续更新自然空转）。
     * userMessage 为原始用户消息（供中断横幅重发），可 null。
     */
    public String startTurn(String sessionId, String userMessage) {
        return startTurn(sessionId, userMessage, null, null);
    }

    /**
     * 开启一个回合（带续跑标记）：任务链目标继承（PLAN-CONTEXT-ANCHOR L3）。
     *
     * <p>目标无锚是「上下文丢失」事故的第一根因——目标只活在会话第一条 user 消息这个
     * 最脆弱的位置，一次硬裁/摘要失手就蒸发。本方法让目标成为回合行的一等字段：
     * 续跑类回合（autoResumeSegment 非空，或消息是「继续/继续当前任务」前缀）继承
     * 时效窗内最近终态回合的 task_goal（为空回退其 user_message），新任务回合以本次
     * 消息为目标。锚点注入与摘要注入都读这一列。
     */
    public String startTurn(String sessionId, String userMessage, Integer autoResumeSegment) {
        return startTurn(sessionId, userMessage, autoResumeSegment, null);
    }

    /**
     * 开启一个回合（带续跑标记与链路家族）：目标继承见上；{@code family}（"chat"/"research"）
     * 是断点续跑的链路存档——重启后从断点继续时按原家族直派（research 任务不被降级成 chat
     * 人设与预算），绕过意图重分类（短续跑消息会被关键词表截胡，见 e734395）。
     */
    public String startTurn(String sessionId, String userMessage, Integer autoResumeSegment, String family) {
        String id = "t" + UUID.randomUUID().toString().replace("-", "");
        try {
            checkId(sessionId, "非法的 sessionId");
            long now = System.currentTimeMillis();
            String goal = resolveGoal(sessionId, userMessage, autoResumeSegment, now);
            jdbc.update("""
                    INSERT INTO agent_turns (id, session_id, status, rounds, user_message, task_goal, family,
                                             pending_tools_json, approvals_json, error, created_at, updated_at)
                    VALUES (?, ?, ?, 0, ?, ?, ?, NULL, NULL, NULL, ?, ?)""",
                    id, sessionId, RUNNING, clamp(userMessage, MAX_USER_MESSAGE),
                    clamp(goal, MAX_TASK_GOAL), family, now, now);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.warn("回合落盘失败（不影响对话）: sessionId={} error={}", sessionId, e.getMessage());
        }
        return id;
    }

    /** 续跑判定：前端透传的段标记非空，或消息本身是裸「继续」/带目标的「继续当前任务：…」。 */
    public static boolean isResumeLike(String message, Integer autoResumeSegment) {
        if (autoResumeSegment != null && autoResumeSegment > 0) {
            return true;
        }
        if (message == null) {
            return false;
        }
        String t = message.strip();
        return t.equals("继续") || t.startsWith("继续当前任务");
    }

    /** 任务链目标解析：续跑继承时效窗内最近终态回合的目标，否则以本次消息为目标。 */
    private String resolveGoal(String sessionId, String userMessage, Integer autoResumeSegment, long now) {
        if (!isResumeLike(userMessage, autoResumeSegment)) {
            return userMessage;
        }
        try {
            var rows = jdbc.queryForList("""
                    SELECT task_goal, user_message FROM agent_turns
                    WHERE session_id = ? AND status IN (?, ?, ?) AND updated_at >= ?
                    ORDER BY updated_at DESC LIMIT 1""",
                    sessionId, COMPLETED, FAILED, INTERRUPTED, now - GOAL_INHERIT_WINDOW_MS);
            if (rows.isEmpty()) {
                return userMessage;
            }
            String goal = (String) rows.get(0).get("task_goal");
            if (goal == null || goal.isBlank()) {
                goal = (String) rows.get(0).get("user_message");
            }
            return goal == null || goal.isBlank() ? userMessage : goal;
        } catch (Exception e) {
            log.warn("任务目标继承查询失败（按新任务处理）: sessionId={} error={}", sessionId, e.getMessage());
            return userMessage;
        }
    }

    /**
     * 轮次更新（chatRequestTransformer 每轮调用）。带活跃状态守卫：
     * 幽灵流（SSE 超时后被弃、仍在生成的旧流）迟到的 bump 不得改写已终态回合的轮数。
     */
    public void updateRounds(String turnId, int rounds) {
        try {
            jdbc.update("UPDATE agent_turns SET rounds = ?, updated_at = ? WHERE id = ? AND status IN (?, ?)",
                    Math.max(0, rounds), System.currentTimeMillis(), turnId, RUNNING, AWAITING_APPROVAL);
        } catch (Exception e) {
            log.warn("回合轮次更新失败: turnId={} error={}", turnId, e.getMessage());
        }
    }

    /** 登记一次尚未完成的工具调用（beforeToolExecution）。 */
    public void addPendingTool(String turnId, PendingTool tool) {
        if (tool == null) {
            return;
        }
        try {
            synchronized (jsonLock) {
                List<PendingTool> list = readPending(turnId);
                if (list.size() >= MAX_PENDING) {
                    return;
                }
                list.add(new PendingTool(tool.id(), tool.name(),
                        clamp(tool.arguments(), MAX_TOOL_JSON)));
                updatePending(turnId, list);
            }
        } catch (Exception e) {
            log.warn("pending 工具登记失败: turnId={} error={}", turnId, e.getMessage());
        }
    }

    /** 工具完成：按名称移除首个匹配的 pending（id 缺失时的兜底匹配口径）。 */
    public void removePendingTool(String turnId, String toolName) {
        try {
            synchronized (jsonLock) {
                List<PendingTool> list = readPending(turnId);
                if (list.isEmpty()) {
                    return;
                }
                for (int i = 0; i < list.size(); i++) {
                    String name = list.get(i).name();
                    if (name != null && name.equals(toolName)) {
                        list.remove(i);
                        break;
                    }
                }
                updatePending(turnId, list);
            }
        } catch (Exception e) {
            log.warn("pending 工具移除失败: turnId={} error={}", turnId, e.getMessage());
        }
    }

    /** 进入审批等待（工具线程发起确认时）。 */
    public void markAwaitingApproval(String turnId) {
        transition(turnId, RUNNING, AWAITING_APPROVAL);
    }

    /** 审批尘埃落定（放行/拒绝/超时）后回到 RUNNING。 */
    public void markRunning(String turnId) {
        transition(turnId, AWAITING_APPROVAL, RUNNING);
    }

    /** 追加一条审批记录（默认 PENDING）。 */
    public void appendApproval(String turnId, String confirmId, String kind, String description) {
        try {
            synchronized (jsonLock) {
                List<Approval> list = readApprovals(turnId);
                list.add(new Approval(confirmId, kind == null ? "shell" : kind,
                        clamp(description, MAX_TOOL_JSON), APPROVAL_PENDING,
                        System.currentTimeMillis(), 0L));
                updateApprovals(turnId, list);
            }
        } catch (Exception e) {
            log.warn("审批记录落盘失败: turnId={} confirmId={} error={}", turnId, confirmId, e.getMessage());
        }
    }

    /**
     * 回执某条审批：在 sessionId 的活跃回合内找 confirmId 匹配的 PENDING 记录改状态。
     * 回合已结束/不存在（如重启后）或无匹配的 PENDING 记录则空转返回 false——对账会把
     * 遗留 PENDING 统一置 EXPIRED。返回是否真的匹配并改写了记录（调用方据此决定是否
     * 把回合拉回 RUNNING，防止无匹配时误翻转）。
     */
    public boolean settleApproval(String sessionId, String confirmId, String newState) {
        try {
            synchronized (jsonLock) {
                AgentTurn turn = findActiveBySession(sessionId);
                if (turn == null) {
                    return false;
                }
                List<Approval> list = new ArrayList<>(turn.approvals());
                for (int i = 0; i < list.size(); i++) {
                    Approval a = list.get(i);
                    if (APPROVAL_PENDING.equals(a.state()) && a.confirmId() != null
                            && a.confirmId().equals(confirmId)) {
                        list.set(i, new Approval(a.confirmId(), a.kind(), a.description(),
                                newState, a.requestedAt(), System.currentTimeMillis()));
                        updateApprovals(turn.id(), list);
                        return true;
                    }
                }
                return false;
            }
        } catch (Exception e) {
            log.warn("审批回执落盘失败: sessionId={} confirmId={} error={}", sessionId, confirmId, e.getMessage());
            return false;
        }
    }

    /**
     * 结束回合（单向）：仅 RUNNING / AWAITING_APPROVAL 可流转到终态，重复调用空转。
     * 返回是否实际写入（供调用方记日志）。
     */
    public boolean finishTurn(String turnId, String status, String error) {
        try {
            // 终态同时清 pending_tools_json：onError/看门狗路径不再残留"执行中"的幽灵工具
            int rows = jdbc.update("""
                    UPDATE agent_turns SET status = ?, error = ?, pending_tools_json = '[]', updated_at = ?
                    WHERE id = ? AND status IN (?, ?)""",
                    status, clamp(error, MAX_ERROR), System.currentTimeMillis(),
                    turnId, RUNNING, AWAITING_APPROVAL);
            pruneTerminalIfNeeded();
            return rows > 0;
        } catch (Exception e) {
            log.warn("回合收尾落盘失败: turnId={} status={} error={}", turnId, status, error, e.getMessage());
            return false;
        }
    }

    /**
     * 时效窗内最近一个终态回合的 id（PLAN-SUBAGENT-MVP P2-1 阶段 B：前端续跑准入时据此
     * 代用户抢占上一回合的续跑权）。无/出错返回 null。
     */
    public String latestTerminalTurnId(String sessionId) {
        try {
            checkId(sessionId, "非法的 sessionId");
            var rows = jdbc.queryForList("""
                    SELECT id FROM agent_turns
                    WHERE session_id = ? AND status IN (?, ?, ?) AND updated_at >= ?
                    ORDER BY updated_at DESC LIMIT 1""",
                    sessionId, COMPLETED, FAILED, INTERRUPTED,
                    System.currentTimeMillis() - GOAL_INHERIT_WINDOW_MS);
            return rows.isEmpty() ? null : (String) rows.get(0).get("id");
        } catch (Exception e) {
            log.warn("最近终态回合查询失败: sessionId={} {}", sessionId, e.getMessage());
            return null;
        }
    }

    /**
     * 回合是否属于该会话（PLAN-SUBAGENT-MVP P2-1 阶段 B：前端回传的 resumeTurnId 需校验归属，
     * 防跨会话抢别人的续跑权）。查不到返回 false。
     */
    public boolean turnBelongsToSession(String sessionId, String turnId) {
        if (sessionId == null || turnId == null || turnId.isBlank()) {
            return false;
        }
        try {
            checkId(sessionId, "非法的 sessionId");
            Integer n = jdbc.queryForObject(
                    "SELECT COUNT(1) FROM agent_turns WHERE id = ? AND session_id = ?",
                    Integer.class, turnId, sessionId);
            return n != null && n > 0;
        } catch (Exception e) {
            log.warn("回合归属校验失败: sessionId={} turnId={} {}", sessionId, turnId, e.getMessage());
            return false;
        }
    }

    // ==================== 查询 ====================

    /**
     * 续跑抢占（PLAN-SUBAGENT-MVP P2-1）：对已收口的回合行原子置位 auto_resume_claimed，
     * 影响行数 1 = 抢到（本方负责续跑），0 = 对方已抢（前端与后端先到先得，防双倍消耗）。
     * 落盘失败按「没抢到」处理（fail-closed：宁可少续一次也不双跑）。
     */
    public boolean claimAutoResume(String turnId) {
        if (turnId == null) {
            return false;
        }
        try {
            return jdbc.update("""
                    UPDATE agent_turns SET auto_resume_claimed = 1
                    WHERE id = ? AND auto_resume_claimed = 0""",
                    turnId) == 1;
        } catch (Exception e) {
            log.warn("续跑抢占落盘失败（按未抢到处理）: turnId={} {}", turnId, e.getMessage());
            return false;
        }
    }

    /**
     * 记续跑阻塞（PLAN-SUBAGENT-MVP P2-1 三硬规则）：段数撞顶等需人工介入的场景，
     * 落库留痕——只写日志的话进程重启后无人知道这个会话续跑撞顶过。
     * 落盘失败只告警，不影响续跑主流程（此处已是终态，不再续跑）。
     */
    public void markResumeBlocker(String turnId, String reason) {
        if (turnId == null || reason == null || reason.isBlank()) {
            return;
        }
        try {
            jdbc.update("""
                    UPDATE agent_turns SET resume_blocker = ?, updated_at = ? WHERE id = ?""",
                    clamp(reason, MAX_ERROR), System.currentTimeMillis(), turnId);
        } catch (Exception e) {
            log.warn("续跑阻塞落盘失败: turnId={} {}", turnId, e.getMessage());
        }
    }

    /** 按回合 id 查完整状态；未知/出错返回 null。 */
    public AgentTurn byId(String turnId) {
        if (turnId == null) {
            return null;
        }
        try {
            var rows = jdbc.queryForList("SELECT " + SELECT_COLUMNS + " FROM agent_turns WHERE id = ?", turnId);
            return rows.isEmpty() ? null : fromRow(rows.get(0));
        } catch (Exception e) {
            log.warn("回合查询失败: turnId={} {}", turnId, e.getMessage());
            return null;
        }
    }

    /** 会话的活跃回合（最多一个——会话锁保证串行）；无/出错返回 null。 */
    public AgentTurn findActiveBySession(String sessionId) {
        try {
            checkId(sessionId, "非法的 sessionId");
            var rows = jdbc.queryForList("""
                    SELECT id, session_id, status, rounds, user_message, task_goal, family, pending_tools_json,
                           approvals_json, error, created_at, updated_at, resume_blocker
                    FROM agent_turns WHERE session_id = ? AND status IN (?, ?)
                    ORDER BY created_at DESC LIMIT 1""",
                    sessionId, RUNNING, AWAITING_APPROVAL);
            return rows.isEmpty() ? null : fromRow(rows.get(0));
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.warn("活跃回合查询失败: sessionId={} error={}", sessionId, e.getMessage());
            return null;
        }
    }

    /**
     * 当前活跃回合的任务目标（无活跃回合或目标为空返回 null）。
     * 任务锚点注入（AssistantRegistry，每轮出站请求）与压缩摘要注入共用——
     * 目标只在干活期间入窗，闲聊会话零噪音。
     */
    public String activeTaskGoal(String sessionId) {
        AgentTurn t = findActiveBySession(sessionId);
        if (t == null) {
            return null;
        }
        return t.taskGoal() == null || t.taskGoal().isBlank() ? null : t.taskGoal();
    }

    /** 某回合的任务目标（预算耗尽横幅的续跑简报用）；无/出错返回 null。 */
    public String goalOfTurn(String turnId) {
        try {
            var rows = jdbc.queryForList("SELECT task_goal FROM agent_turns WHERE id = ?", turnId);
            if (rows.isEmpty()) {
                return null;
            }
            String goal = (String) rows.get(0).get("task_goal");
            return goal == null || goal.isBlank() ? null : goal;
        } catch (Exception e) {
            log.warn("回合目标查询失败: turnId={} error={}", turnId, e.getMessage());
            return null;
        }
    }

    /**
     * 会话在时间窗内最近的 INTERRUPTED 回合（中断横幅查询）；无则 empty。
     * 中断之后开启过新回合（不论结局）即视为「聊天已继续」，不再返回旧中断——
     * 横幅只在被打断的回合仍是该会话最后一个回合时才值得打扰。
     * 查询异常同样返回 empty（横幅属于体验增强，不值得报错）。
     */
    public Optional<AgentTurn> latestInterrupted(String sessionId, long withinMillis) {
        try {
            checkId(sessionId, "非法的 sessionId");
            var rows = jdbc.queryForList("""
                    SELECT %s
                    FROM agent_turns
                    WHERE session_id = ? AND status = ? AND updated_at >= ?
                      AND NOT EXISTS (
                          SELECT 1 FROM agent_turns later
                          WHERE later.session_id = agent_turns.session_id
                            AND later.created_at > agent_turns.updated_at)
                    ORDER BY updated_at DESC LIMIT 1""".formatted(SELECT_COLUMNS),
                    sessionId, INTERRUPTED, System.currentTimeMillis() - Math.max(0, withinMillis));
            return rows.isEmpty() ? Optional.empty() : Optional.of(fromRow(rows.get(0)));
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.warn("中断回合查询失败: sessionId={} error={}", sessionId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 按 id 精确查找可断点续跑的回合（断点续跑入口的校验查询）：须同会话、INTERRUPTED
     * 状态且在时间窗内（过旧的中断不再续跑，与横幅查询窗口同口径）。不满足返回 empty。
     */
    public Optional<AgentTurn> findResumable(String sessionId, String turnId, long withinMillis) {
        try {
            checkId(sessionId, "非法的 sessionId");
            checkId(turnId, "非法的 turnId");
            var rows = jdbc.queryForList("""
                    SELECT id, session_id, status, rounds, user_message, task_goal, family, pending_tools_json,
                           approvals_json, error, created_at, updated_at, resume_blocker
                    FROM agent_turns
                    WHERE session_id = ? AND id = ? AND status = ? AND updated_at >= ?""",
                    sessionId, turnId, INTERRUPTED, System.currentTimeMillis() - Math.max(0, withinMillis));
            return rows.isEmpty() ? Optional.empty() : Optional.of(fromRow(rows.get(0)));
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.warn("续跑回合查询失败: sessionId={} turnId={} error={}", sessionId, turnId, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 启动对账：活跃回合置 INTERRUPTED，其 PENDING 审批置 EXPIRED。
     * 只处理 {@code updated_at} 早于 {@code now - olderThanMillis} 的行——真实崩溃遗留的回合
     * 必然远早于此；刚启动瞬间创建的活跃回合不被误伤（Web 服务器先于 ready 事件接客的窗口）。
     * 只应在启动时调用。返回对账的回合数。
     */
    public int interruptAllActive(long olderThanMillis) {
        long cutoff = System.currentTimeMillis() - Math.max(0, olderThanMillis);
        List<AgentTurn> active;
        try {
            var rows = jdbc.queryForList("""
                    SELECT id, session_id, status, rounds, user_message, task_goal, family, pending_tools_json,
                           approvals_json, error, created_at, updated_at, resume_blocker
                    FROM agent_turns WHERE status IN (?, ?) AND updated_at <= ?""",
                    RUNNING, AWAITING_APPROVAL, cutoff);
            active = rows.stream().map(this::fromRow).toList();
        } catch (Exception e) {
            log.warn("启动对账查询失败: {}", e.getMessage());
            return 0;
        }
        for (AgentTurn turn : active) {
            try {
                synchronized (jsonLock) {
                    boolean hasPending = turn.approvals().stream()
                            .anyMatch(a -> APPROVAL_PENDING.equals(a.state()));
                    if (hasPending) {
                        List<Approval> updated = turn.approvals().stream()
                                .map(a -> APPROVAL_PENDING.equals(a.state())
                                        ? new Approval(a.confirmId(), a.kind(), a.description(),
                                        APPROVAL_EXPIRED, a.requestedAt(), System.currentTimeMillis())
                                        : a)
                                .toList();
                        updateApprovals(turn.id(), updated);
                    }
                }
                finishTurn(turn.id(), INTERRUPTED, null);
            } catch (Exception e) {
                log.warn("启动对账单条失败: turnId={} error={}", turn.id(), e.getMessage());
            }
        }
        return active.size();
    }

    // ==================== 内部 ====================

    private static final String SELECT_COLUMNS =
            "id, session_id, status, rounds, user_message, task_goal, family, pending_tools_json, approvals_json,"
            + " error, created_at, updated_at, resume_blocker";

    private AgentTurn fromRow(java.util.Map<String, Object> row) {
        List<PendingTool> pending = new ArrayList<>();
        Object pendingJson = row.get("pending_tools_json");
        if (pendingJson != null && !String.valueOf(pendingJson).isBlank()) {
            try {
                List<PendingTool> parsed = json.readValue(String.valueOf(pendingJson),
                        new TypeReference<List<PendingTool>>() {
                        });
                if (parsed != null) {
                    pending.addAll(parsed);
                }
            } catch (Exception e) {
                log.warn("pending_tools 解析失败，按空处理: {}", e.getMessage());
            }
        }
        List<Approval> approvals = new ArrayList<>();
        Object approvalsJson = row.get("approvals_json");
        if (approvalsJson != null && !String.valueOf(approvalsJson).isBlank()) {
            try {
                List<Approval> parsed = json.readValue(String.valueOf(approvalsJson),
                        new TypeReference<List<Approval>>() {
                        });
                if (parsed != null) {
                    approvals.addAll(parsed);
                }
            } catch (Exception e) {
                log.warn("approvals 解析失败，按空处理: {}", e.getMessage());
            }
        }
        return new AgentTurn(
                String.valueOf(row.get("id")),
                String.valueOf(row.get("session_id")),
                String.valueOf(row.get("status")),
                row.get("rounds") instanceof Number n ? n.intValue() : 0,
                (String) row.get("user_message"),
                (String) row.get("task_goal"),
                (String) row.get("family"),
                List.copyOf(pending),
                List.copyOf(approvals),
                (String) row.get("error"),
                asLong(row.get("created_at")),
                asLong(row.get("updated_at")),
                (String) row.get("resume_blocker"));
    }

    private List<PendingTool> readPending(String turnId) {
        var rows = jdbc.queryForList("SELECT pending_tools_json FROM agent_turns WHERE id = ?", turnId);
        if (rows.isEmpty() || rows.get(0).get("pending_tools_json") == null) {
            return new ArrayList<>();
        }
        try {
            List<PendingTool> parsed = json.readValue(String.valueOf(rows.get(0).get("pending_tools_json")),
                    new TypeReference<List<PendingTool>>() {
                    });
            return parsed == null ? new ArrayList<>() : new ArrayList<>(parsed);
        } catch (Exception e) {
            log.warn("pending_tools 解析失败，按空重建: {}", e.getMessage());
            return new ArrayList<>();
        }
    }

    private void updatePending(String turnId, List<PendingTool> list) {
        String out = serializeList(list);
        jdbc.update("UPDATE agent_turns SET pending_tools_json = ?, updated_at = ? WHERE id = ?",
                out, System.currentTimeMillis(), turnId);
    }

    private List<Approval> readApprovals(String turnId) {
        var rows = jdbc.queryForList("SELECT approvals_json FROM agent_turns WHERE id = ?", turnId);
        if (rows.isEmpty() || rows.get(0).get("approvals_json") == null) {
            return new ArrayList<>();
        }
        try {
            List<Approval> parsed = json.readValue(String.valueOf(rows.get(0).get("approvals_json")),
                    new TypeReference<List<Approval>>() {
                    });
            return parsed == null ? new ArrayList<>() : new ArrayList<>(parsed);
        } catch (Exception e) {
            log.warn("approvals 解析失败，按空重建: {}", e.getMessage());
            return new ArrayList<>();
        }
    }

    private void updateApprovals(String turnId, List<Approval> list) {
        String out = serializeList(list);
        jdbc.update("UPDATE agent_turns SET approvals_json = ?, updated_at = ? WHERE id = ?",
                out, System.currentTimeMillis(), turnId);
    }

    /** JSON 序列化（失败转运行时异常，由调用方的吞异常逻辑兜住）。 */
    private String serializeList(List<?> list) {
        try {
            return json.writeValueAsString(list);
        } catch (Exception e) {
            throw new IllegalStateException("回合 JSON 序列化失败: " + e.getMessage(), e);
        }
    }

    /** 状态流转（带来源校验，单向）。 */
    private void transition(String turnId, String from, String to) {
        try {
            jdbc.update("UPDATE agent_turns SET status = ?, updated_at = ? WHERE id = ? AND status = ?",
                    to, System.currentTimeMillis(), turnId, from);
        } catch (Exception e) {
            log.warn("回合状态流转失败: turnId={} {}→{} error={}", turnId, from, to, e.getMessage());
        }
    }

    /** 终态行环形修剪：只删终态里超出最近 KEEP_TERMINAL 的行（活跃回合绝不波及）。 */
    private void pruneTerminalIfNeeded() {
        try {
            jdbc.update("""
                    DELETE FROM agent_turns
                    WHERE status IN (?, ?, ?)
                      AND id NOT IN (
                        SELECT id FROM agent_turns
                        WHERE status IN (?, ?, ?)
                        ORDER BY updated_at DESC LIMIT ?
                    )""",
                    COMPLETED, FAILED, INTERRUPTED,
                    COMPLETED, FAILED, INTERRUPTED, KEEP_TERMINAL);
        } catch (Exception e) {
            log.debug("终态回合修剪失败: {}", e.getMessage());
        }
    }

    /** 测试专用：把回合 updated_at 拨到指定时刻（目标继承时效窗边界用），包级可见。 */
    void backdateUpdatedAtForTest(String turnId, long updatedAt) {
        try {
            jdbc.update("UPDATE agent_turns SET updated_at = ? WHERE id = ?", updatedAt, turnId);
        } catch (Exception e) {
            log.warn("测试拨钟失败: turnId={} error={}", turnId, e.getMessage());
        }
    }

    /** 删除会话时级联清回合（HiMateService.deleteSession 调用；会话生成中拒绝在上游已挡）。 */
    public int deleteBySession(String sessionId) {
        try {
            checkId(sessionId, "非法的 sessionId");
            return jdbc.update("DELETE FROM agent_turns WHERE session_id = ?", sessionId);
        } catch (Exception e) {
            log.warn("级联删除回合失败: session={} error={}", sessionId, e.getMessage());
            return 0;
        }
    }

    private static void checkId(String id, String message) {
        if (id == null || !SessionMetaStore.SAFE_ID.matcher(id).matches()) {
            throw new IllegalArgumentException(message);
        }
    }

    private static String clamp(String text, int max) {
        if (text == null) {
            return null;
        }
        String trimmed = text.strip();
        return trimmed.length() > max ? trimmed.substring(0, max) : trimmed;
    }

    private static long asLong(Object raw) {
        return raw instanceof Number n ? n.longValue() : 0L;
    }
}
