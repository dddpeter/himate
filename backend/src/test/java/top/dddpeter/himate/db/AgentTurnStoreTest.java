package top.dddpeter.himate.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Agent 回合持久化单测：生命周期流转、pending 工具、审批记录、启动对账、中断窗口查询。
 */
class AgentTurnStoreTest {

    @TempDir
    Path tempDir;

    private AgentTurnStore newStore() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new AgentTurnStore(jdbc, new com.fasterxml.jackson.databind.ObjectMapper());
    }

    @Test
    void 建表幂等且回合生命周期落盘() {
        AgentTurnStore store = newStore();
        String turnId = store.startTurn("s-life", "帮我看看这个文件");
        assertNotNull(turnId);

        AgentTurnStore.AgentTurn active = store.findActiveBySession("s-life");
        assertNotNull(active);
        assertEquals(AgentTurnStore.RUNNING, active.status());
        assertEquals("帮我看看这个文件", active.userMessage());

        store.updateRounds(turnId, 3);
        assertTrue(store.finishTurn(turnId, AgentTurnStore.COMPLETED, null), "活跃回合可流转到终态");
        assertTrue(store.findActiveBySession("s-life") == null, "终态后不再算活跃");
        Optional<AgentTurnStore.AgentTurn> interrupted = store.latestInterrupted("s-life", 60_000);
        assertTrue(interrupted.isEmpty(), "COMPLETED 不算 INTERRUPTED");
    }

    @Test
    void 终态单向不可被迟到兜底覆盖() {
        AgentTurnStore store = newStore();
        String turnId = store.startTurn("s-oneway", "x");
        assertTrue(store.finishTurn(turnId, AgentTurnStore.FAILED, "上游失败"));
        assertFalse(store.finishTurn(turnId, AgentTurnStore.COMPLETED, null), "FAILED 不能被 COMPLETED 覆盖");
        assertTrue(store.findActiveBySession("s-oneway") == null, "FAILED 是终态，不再活跃");
    }

    @Test
    void 终态回合拒绝迟到轮次且终态清pending工具() {
        // 幽灵流场景：SSE 超时摘除后旧流仍在生成，迟到的 bump 与未完成的工具登记
        // 都不得污染已终态的回合
        var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        AgentTurnStore store = new AgentTurnStore(jdbc, new com.fasterxml.jackson.databind.ObjectMapper());

        String turnId = store.startTurn("s-ghost", "评审任务");
        store.addPendingTool(turnId, new AgentTurnStore.PendingTool("t1", "executeCommand", "{}"));
        store.updateRounds(turnId, 5);
        assertTrue(store.finishTurn(turnId, AgentTurnStore.FAILED, "上游失败"));

        store.updateRounds(turnId, 99);
        var row = jdbc.queryForMap("SELECT rounds, pending_tools_json FROM agent_turns WHERE id = ?", turnId);
        assertEquals(5, ((Number) row.get("rounds")).intValue(), "终态回合的轮数不得被迟到 bump 改写");
        assertEquals("[]", String.valueOf(row.get("pending_tools_json")), "终态应清空 pending 工具登记");
    }

    @Test
    void pending工具按名称首个匹配移除() {
        AgentTurnStore store = newStore();
        String turnId = store.startTurn("s-tools", "x");
        store.addPendingTool(turnId, new AgentTurnStore.PendingTool("c1", "executeCommand", "{\"command\":\"dir\"}"));
        store.addPendingTool(turnId, new AgentTurnStore.PendingTool("c2", "executeCommand", "{\"command\":\"echo hi\"}"));

        store.removePendingTool(turnId, "executeCommand");
        AgentTurnStore.AgentTurn turn = store.findActiveBySession("s-tools");
        assertEquals(1, turn.pendingTools().size());
        assertEquals("c2", turn.pendingTools().get(0).id(), "应移除首个匹配，保留第二个");

        store.removePendingTool(turnId, "不存在");
        assertEquals(1, store.findActiveBySession("s-tools").pendingTools().size());
    }

    @Test
    void 审批记录追加回执与状态流转() {
        AgentTurnStore store = newStore();
        String turnId = store.startTurn("s-approval", "删掉临时目录");
        store.appendApproval(turnId, "sh-1", "shell", "rm /tmp/x");

        store.markAwaitingApproval(turnId);
        assertEquals(AgentTurnStore.AWAITING_APPROVAL, store.findActiveBySession("s-approval").status());

        assertTrue(store.settleApproval("s-approval", "sh-1", AgentTurnStore.APPROVAL_APPROVED), "PENDING 审批应匹配");
        AgentTurnStore.AgentTurn turn = store.findActiveBySession("s-approval");
        assertEquals(1, turn.approvals().size());
        assertEquals(AgentTurnStore.APPROVAL_APPROVED, turn.approvals().get(0).state());

        store.markRunning(turnId);
        assertEquals(AgentTurnStore.RUNNING, store.findActiveBySession("s-approval").status());
    }

    @Test
    void 审批回执匹配性如实返回() {
        // 无匹配必须返回 false：调用方（persistSettle）据此决定是否把回合拉回 RUNNING，
        // 防止重复回执/已被对账置 EXPIRED 的审批误翻转回合状态
        AgentTurnStore store = newStore();
        String turnId = store.startTurn("s-match", "x");
        store.appendApproval(turnId, "sh-1", "shell", "x");

        assertFalse(store.settleApproval("s-match", "sh-404", AgentTurnStore.APPROVAL_APPROVED), "不存在的审批不匹配");
        assertTrue(store.settleApproval("s-match", "sh-1", AgentTurnStore.APPROVAL_APPROVED));
        assertFalse(store.settleApproval("s-match", "sh-1", AgentTurnStore.APPROVAL_REJECTED), "已回执的不再匹配");
    }

    @Test
    void 无活跃回合时回执空转() {
        AgentTurnStore store = newStore();
        // 没有任何回合：不抛错即可
        store.settleApproval("s-none", "sh-9", AgentTurnStore.APPROVAL_REJECTED);
        // 已终态的回合：同样空转（settle 只找活跃回合）
        String turnId = store.startTurn("s-done", "x");
        store.appendApproval(turnId, "sh-2", "shell", "x");
        store.finishTurn(turnId, AgentTurnStore.COMPLETED, null);
        store.settleApproval("s-done", "sh-2", AgentTurnStore.APPROVAL_APPROVED);
        var jdbc = new JdbcTemplate(new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath()));
        var rows = jdbc.queryForList("SELECT approvals_json FROM agent_turns WHERE id = ?", turnId);
        assertTrue(String.valueOf(rows.get(0).get("approvals_json")).contains(AgentTurnStore.APPROVAL_PENDING),
                "终态回合的审批不被回执，仍为 PENDING");
    }

    @Test
    void 启动对账把活跃回合置INTERRUPTED且PENDING审批置EXPIRED() {
        AgentTurnStore store = newStore();
        String t1 = store.startTurn("s-r1", "任务一");
        String t2 = store.startTurn("s-r2", "任务二");
        store.appendApproval(t2, "sh-3", "write_file", "写敏感文件");
        store.markAwaitingApproval(t2);
        // 已终态回合不受影响
        String t3 = store.startTurn("s-r3", "任务三");
        store.finishTurn(t3, AgentTurnStore.COMPLETED, null);

        int count = store.interruptAllActive(0);
        assertEquals(2, count);

        Optional<AgentTurnStore.AgentTurn> i1 = store.latestInterrupted("s-r1", 60_000);
        assertTrue(i1.isPresent());
        assertEquals(AgentTurnStore.INTERRUPTED, i1.get().status());

        Optional<AgentTurnStore.AgentTurn> i2 = store.latestInterrupted("s-r2", 60_000);
        assertTrue(i2.isPresent());
        assertEquals(AgentTurnStore.APPROVAL_EXPIRED, i2.get().approvals().get(0).state());
        // 再跑一次对账：终态后幂等
        assertEquals(0, store.interruptAllActive(0));
    }

    @Test
    void 对账宽限窗口内的活跃回合不误伤() {
        AgentTurnStore store = newStore();
        store.startTurn("s-grace", "刚创建");
        // 宽限 1 小时：刚写入的活跃回合不被对账波及
        assertEquals(0, store.interruptAllActive(3600_000L));
        assertEquals(AgentTurnStore.RUNNING, store.findActiveBySession("s-grace").status());
    }

    @Test
    void 中断查询按时间窗过滤() throws Exception {
        AgentTurnStore store = newStore();
        store.startTurn("s-window", "旧中断");
        store.interruptAllActive(0);
        // 时间窗内可见
        assertTrue(store.latestInterrupted("s-window", 60_000).isPresent());
        // 手动把 updated_at 拨回 2 小时前，窗口 1 小时应查不到
        var jdbc = new JdbcTemplate(new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath()));
        jdbc.update("UPDATE agent_turns SET updated_at = ? WHERE session_id = 's-window'",
                System.currentTimeMillis() - 2 * 3600_000L);
        assertTrue(store.latestInterrupted("s-window", 3600_000L).isEmpty());
    }

    @Test
    void 非法sessionId抛出且未知turnId写入空转() {
        AgentTurnStore store = newStore();
        assertThrows(IllegalArgumentException.class, () -> store.startTurn("../evil", "x"));
        assertThrows(IllegalArgumentException.class, () -> store.findActiveBySession("bad id!"));
        assertThrows(IllegalArgumentException.class, () -> store.latestInterrupted("", 1000));
        // 不存在的 turnId：更新/收尾都不抛
        store.updateRounds("t-nonexistent", 1);
        assertFalse(store.finishTurn("t-nonexistent", AgentTurnStore.COMPLETED, null));
    }

    @Test
    void 超长字段与空消息钳制() {
        AgentTurnStore store = newStore();
        String longMessage = "长".repeat(20000);
        String turnId = store.startTurn("s-clamp", longMessage);
        assertEquals(AgentTurnStore.MAX_USER_MESSAGE, store.findActiveBySession("s-clamp").userMessage().length());
        store.addPendingTool(turnId, new AgentTurnStore.PendingTool("c", "tool", "arg".repeat(5000)));
        assertTrue(store.findActiveBySession("s-clamp").pendingTools().get(0).arguments().length()
                <= AgentTurnStore.MAX_TOOL_JSON);
        store.finishTurn(turnId, AgentTurnStore.FAILED, "错".repeat(2000));
        // 收尾只校验不抛即可（error 长度钳制在 SQL 参数里，此处验证链路完整）
    }

    @Test
    void 续跑回合继承任务链目标_新任务重置目标() {
        // PLAN-CONTEXT-ANCHOR L3：目标成为回合行一等字段——续跑继承原始目标，
        // 「继续」不再把活跃回合的 userMessage 顶成目标（时间线图事故的根因）
        AgentTurnStore store = newStore();
        String t1 = store.startTurn("s-goal", "画一张本软件开发历程的时间线图");
        store.finishTurn(t1, AgentTurnStore.FAILED, "exceeded tool calling round trips");

        // 裸「继续」→ 继承上一回合目标
        store.startTurn("s-goal", "继续");
        assertEquals("画一张本软件开发历程的时间线图", store.activeTaskGoal("s-goal"));
        assertEquals("画一张本软件开发历程的时间线图", store.goalOfTurn(
                store.findActiveBySession("s-goal").id()));

        // 再续跑（目标上一格是继承来的）→ 链式回溯仍是原始目标
        String t3 = store.findActiveBySession("s-goal").id();
        store.finishTurn(t3, AgentTurnStore.FAILED, null);
        store.startTurn("s-goal", "继续当前任务：画一张本软件开发历程的时间线图");
        assertEquals("画一张本软件开发历程的时间线图", store.activeTaskGoal("s-goal"));
        String t4 = store.findActiveBySession("s-goal").id();
        store.finishTurn(t4, AgentTurnStore.COMPLETED, null);

        // 用户发新任务 → 目标重置为本次消息
        store.startTurn("s-goal", "现在帮我领美团外卖券");
        assertEquals("现在帮我领美团外卖券", store.activeTaskGoal("s-goal"));
    }

    @Test
    void 时效窗外的继续不继承旧目标_段标记强制视为续跑() {
        AgentTurnStore store = newStore();
        String t1 = store.startTurn("s-fresh", "旧任务");
        store.finishTurn(t1, AgentTurnStore.INTERRUPTED, null);
        // 把上一回合 updated_at 拨到时效窗之外（30 分钟前）
        store.backdateUpdatedAtForTest(t1, System.currentTimeMillis() - AgentTurnStore.GOAL_INHERIT_WINDOW_MS - 60_000);

        // 窗外「继续」：不继承旧目标，按新任务处理
        store.startTurn("s-fresh", "继续");
        assertEquals("继续", store.activeTaskGoal("s-fresh"));

        // 段标记（autoResumeSegment>0）即续跑：即便消息不像续跑也继承上一格目标
        String t2 = store.findActiveBySession("s-fresh").id();
        store.finishTurn(t2, AgentTurnStore.COMPLETED, null);
        store.startTurn("s-fresh", "接着上面干", 3);
        assertEquals("继续", store.activeTaskGoal("s-fresh"), "段标记续跑继承上一格目标（链式）");
    }

    @Test
    void 无活跃回合时锚点查询返回空() {
        AgentTurnStore store = newStore();
        String turnId = store.startTurn("s-idle", "普通消息");
        assertNotNull(store.activeTaskGoal("s-idle"), "活跃回合内目标可用");
        store.finishTurn(turnId, AgentTurnStore.COMPLETED, null);
        assertEquals(null, store.activeTaskGoal("s-idle"), "回合结束后锚点查询为空（闲聊零噪音）");
        assertEquals(null, store.goalOfTurn("nonexistent"), "不存在的回合返回空");
    }

    @Test
    void 家族落盘且中断后保留_断点续跑据此直派原链路() {
        AgentTurnStore store = newStore();
        String t1 = store.startTurn("s-family", "评审这份代码", null, "research");
        assertEquals("research", store.findActiveBySession("s-family").family(), "活跃回合即存家族");

        store.finishTurn(t1, AgentTurnStore.INTERRUPTED, null);
        assertEquals("research", store.latestInterrupted("s-family", 60_000).orElseThrow().family(),
                "中断后家族保留——断点续跑按原家族直派（research 不降级成 chat）");

        // 未存家族的旧数据读出 null：前端只保留「重新发送」
        String t2 = store.startTurn("s-family-old", "旧版回合");
        store.finishTurn(t2, AgentTurnStore.INTERRUPTED, null);
        assertEquals(null, store.latestInterrupted("s-family-old", 60_000).orElseThrow().family());
    }

    @Test
    void findResumable按会话id状态与时间窗校验() {
        AgentTurnStore store = newStore();
        String t1 = store.startTurn("s-resume", "画时间线图", null, "chat");
        store.finishTurn(t1, AgentTurnStore.INTERRUPTED, null);

        assertTrue(store.findResumable("s-resume", t1, 60_000).isPresent(), "同会话窗内 INTERRUPTED 回合可续跑");
        assertTrue(store.findResumable("s-other", t1, 60_000).isEmpty(), "跨会话不可续跑");
        assertTrue(store.findResumable("s-resume", "tdeadbeef", 60_000).isEmpty(), "未知回合不可续跑");

        String t2 = store.startTurn("s-resume2", "x", null, "chat");
        assertTrue(store.findResumable("s-resume2", t2, 60_000).isEmpty(), "RUNNING 活跃回合不可续跑");
        store.finishTurn(t2, AgentTurnStore.INTERRUPTED, null);
        store.backdateUpdatedAtForTest(t2, System.currentTimeMillis() - 120_000);
        assertTrue(store.findResumable("s-resume2", t2, 60_000).isEmpty(), "时间窗外的中断不可续跑");

        assertThrows(IllegalArgumentException.class, () -> store.findResumable("s-resume", "bad id!", 60_000),
                "非法 turnId 直接拒绝");
    }

    @Test
    void 中断后开启过新回合则横幅不再显示旧中断() {
        AgentTurnStore store = newStore();
        String t1 = store.startTurn("s-banner", "被打断的任务");
        store.finishTurn(t1, AgentTurnStore.INTERRUPTED, null);
        // 中断回合仍是最后一个回合：横幅可见
        assertTrue(store.latestInterrupted("s-banner", 60_000).isPresent());

        // 中断后继续聊天（新回合无论结局）：旧中断不再打扰
        String t2 = store.startTurn("s-banner", "中断后的新消息");
        assertTrue(store.latestInterrupted("s-banner", 60_000).isEmpty(), "有更新的回合即视为聊天已继续");
        store.finishTurn(t2, AgentTurnStore.COMPLETED, null);
        assertTrue(store.latestInterrupted("s-banner", 60_000).isEmpty(), "新回合终态后旧中断同样不再显示");
    }

    @Test
    void 续跑抢占先到先得且只能抢一次() {
        AgentTurnStore store = newStore();
        String turnId = store.startTurn("s-claim", "预算耗尽的任务");
        assertTrue(store.finishTurn(turnId, AgentTurnStore.FAILED, "BUDGET_EXHAUSTED"));

        assertTrue(store.claimAutoResume(turnId), "第一次抢占成功");
        assertFalse(store.claimAutoResume(turnId), "重复抢占失败（前端已先手时后端作废）");
        assertFalse(store.claimAutoResume("t-nosuchturn"), "未知回合抢不到");
        assertFalse(store.claimAutoResume(null), "空 turnId 抢不到");
    }

    @Test
    void 最近终态回合查询与抢占互斥() {
        AgentTurnStore store = newStore();
        String t1 = store.startTurn("s-mutex", "任务 A");
        store.finishTurn(t1, AgentTurnStore.FAILED, "BUDGET_EXHAUSTED");

        assertEquals(t1, store.latestTerminalTurnId("s-mutex"), "最近终态回合可查到");
        assertTrue(store.claimAutoResume(t1), "前端先到先得");
        assertFalse(store.claimAutoResume(t1), "后端兜底到期抢不到即作废");

        String t2 = store.startTurn("s-mutex", "继续当前任务：任务 A", 1, "chat");
        store.finishTurn(t2, AgentTurnStore.COMPLETED, null);
        assertEquals(t2, store.latestTerminalTurnId("s-mutex"), "新回合终态后最近终态回合更新");
        assertTrue(store.claimAutoResume(t2), "新回合的续跑权独立");
    }

    @Test
    void 续跑阻塞落库可查() {
        AgentTurnStore store = newStore();
        String turnId = store.startTurn("s-blocker", "长任务");
        store.finishTurn(turnId, AgentTurnStore.FAILED, "BUDGET_EXHAUSTED");

        store.markResumeBlocker(turnId, "段数达上限 20，停手交人工");
        var turn = store.byId(turnId);
        assertNotNull(turn, "回合可查到");
        assertEquals("段数达上限 20，停手交人工", turn.resumeBlocker());

        // 空入参幂等：不抛、不改已有值
        store.markResumeBlocker(turnId, "  ");
        assertEquals("段数达上限 20，停手交人工", store.byId(turnId).resumeBlocker(),
                "空白原因不覆盖已有 blocker");
        store.markResumeBlocker(null, "x");
    }
}
