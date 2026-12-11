package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.db.AgentTurnStore;
import top.dddpeter.himate.db.DbConfig;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ShellConfirmService 单测：放行、拒绝、超时自动拒绝、未知 id、待确认列表，
 * 以及审批落盘（写活跃回合 / 回执状态 / 超时 EXPIRED / 无回合零落盘）。
 */
class ShellConfirmServiceTest {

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
    void 放行后await返回true() {
        ShellConfirmService service = new ShellConfirmService(null);
        String id = service.request("ls -la");
        service.settle(id, true);
        assertTrue(service.await(id, 5));
    }

    @Test
    void 拒绝后await返回false() {
        ShellConfirmService service = new ShellConfirmService(null);
        String id = service.request("rm -rf ./build");
        service.settle(id, false);
        assertFalse(service.await(id, 5));
    }

    @Test
    void 超时自动拒绝() {
        ShellConfirmService service = new ShellConfirmService(null);
        String id = service.request("ping -n 9 127.0.0.1");
        long started = System.currentTimeMillis();
        assertFalse(service.await(id, 1), "未确认超时应拒绝");
        assertTrue(System.currentTimeMillis() - started >= 900, "应至少等待约 1s");
        assertTrue(service.pending().isEmpty(), "超时后清理待确认项");
    }

    @Test
    void 超时后的迟来回执不再生效() {
        // 竞态语义：UI 显示已批准，但命令实际被超时拒绝——回执必须落空并如实返回 false，
        // 让前端能提示"已超时"而不是永远显示"已批准"
        ShellConfirmService service = new ShellConfirmService(null);
        String id = service.request("echo late");
        assertFalse(service.await(id, 1), "超时拒绝");
        assertFalse(service.settle(id, true), "已超时的条目回执不生效");
    }

    @Test
    void 未知id返回false() {
        assertFalse(new ShellConfirmService(null).await("sh-nope", 1));
        assertFalse(new ShellConfirmService(null).settle("sh-nope", true));
    }

    @Test
    void 待确认列表展示命令与状态() {
        ShellConfirmService service = new ShellConfirmService(null);
        service.request("git status");
        List<Map<String, Object>> pending = service.pending();
        assertEquals(1, pending.size());
        assertEquals("git status", pending.get(0).get("command"));
        assertEquals("pending", pending.get(0).get("state"));
        assertTrue(String.valueOf(pending.get(0).get("id")).startsWith("sh-"));
    }

    @Test
    void 待确认列表携带会话id供前端归会话() {
        ShellConfirmService service = new ShellConfirmService(null);
        service.request("s-a", "git status", null, "shell");
        service.request("s-b", "ls", null, "shell");
        List<Map<String, Object>> pending = service.pending();
        assertEquals(2, pending.size());
        assertEquals("s-a", pending.stream().filter(m -> "git status".equals(m.get("command")))
                .findFirst().orElseThrow().get("sessionId"));
        assertEquals("s-b", pending.stream().filter(m -> "ls".equals(m.get("command")))
                .findFirst().orElseThrow().get("sessionId"));
    }

    @Test
    void 会话待确认列表按会话过滤且只含未回执项() {
        ShellConfirmService service = new ShellConfirmService(null);
        String a1 = service.request("s-a", "git status", null, "shell");
        service.request("s-a", "ls", null, "shell");
        service.request("s-b", "df -h", null, "shell");
        assertEquals(2, service.pendingFor("s-a").size(), "只含本会话的项");
        assertEquals(1, service.pendingFor("s-b").size(), "只含本会话的项");
        assertTrue(service.pendingFor("s-nope").isEmpty(), "无归属会话为空");
        assertTrue(service.pendingFor(null).isEmpty(), "null 会话为空");
        service.settle(a1, true);
        assertEquals(1, service.pendingFor("s-a").size(), "回执后不再出现在补发列表");
    }

    @Test
    void 并发等待与回执正确配对() throws Exception {
        ShellConfirmService service = new ShellConfirmService(null);
        String id = service.request("echo hi");
        CompletableFuture<Boolean> waiter = CompletableFuture.supplyAsync(() -> service.await(id, 5));
        Thread.sleep(200);
        assertFalse(waiter.isDone(), "未回执时应阻塞");
        service.settle(id, true);
        assertTrue(waiter.get(), "回执后继续执行");
    }

    // ==================== 审批落盘 ====================

    @Test
    void 带会话的确认写入活跃回合并随回执流转() {
        AgentTurnStore store = newStore();
        store.startTurn("s-c1", "执行命令");
        ShellConfirmService service = new ShellConfirmService(store);

        String id = service.request("s-c1", "git status", null, "shell");
        AgentTurnStore.AgentTurn turn = store.findActiveBySession("s-c1");
        assertNotNull(turn);
        assertEquals(AgentTurnStore.AWAITING_APPROVAL, turn.status(), "登记即置 AWAITING_APPROVAL");
        assertEquals(1, turn.approvals().size());
        assertEquals(AgentTurnStore.APPROVAL_PENDING, turn.approvals().get(0).state());
        assertEquals("git status", turn.approvals().get(0).description());

        service.settle(id, true);
        turn = store.findActiveBySession("s-c1");
        assertEquals(AgentTurnStore.APPROVAL_APPROVED, turn.approvals().get(0).state());
        assertEquals(AgentTurnStore.RUNNING, turn.status(), "回执后回合回 RUNNING");
    }

    @Test
    void 超时把审批置EXPIRED且回合回RUNNING() {
        AgentTurnStore store = newStore();
        store.startTurn("s-c2", "执行命令");
        ShellConfirmService service = new ShellConfirmService(store);

        String id = service.request("s-c2", "ping -n 9 127.0.0.1", null, "shell");
        assertFalse(service.await(id, 1), "超时应拒绝");

        AgentTurnStore.AgentTurn turn = store.findActiveBySession("s-c2");
        assertEquals(AgentTurnStore.APPROVAL_EXPIRED, turn.approvals().get(0).state());
        assertEquals(AgentTurnStore.RUNNING, turn.status());
    }

    @Test
    void 无活跃回合或无会话时零落盘不抛() {
        AgentTurnStore store = newStore();
        ShellConfirmService service = new ShellConfirmService(store);
        // 无活跃回合：登记/回执都不落盘也不抛
        String id = service.request("s-none", "dir", null, "shell");
        assertNull(store.findActiveBySession("s-none"));
        service.settle(id, true);
        // 旧签名（无会话上下文）：不落盘不抛
        service.request("ls -la");
        service.settle(service.request("ls"), false);
        assertNull(store.findActiveBySession("s-none"));
    }

    // ==================== 免重复确认（2026-12-11 去死环化） ====================

    @Test
    void 带放行键的确认通过后记入会话级放行集() {
        ShellConfirmService service = new ShellConfirmService(null);
        String id = service.request("s", "pkg", "覆盖敏感文件：pkg", "write_file", "write_file:pkg");
        assertFalse(service.hasGrant("s", "write_file:pkg"));
        service.settle(id, true);
        assertTrue(service.hasGrant("s", "write_file:pkg"), "放行后应记入会话级放行集");
        // 拒绝或无键不记
        String id2 = service.request("s", "x", "覆盖敏感文件：x", "write_file", "write_file:x");
        service.settle(id2, false);
        assertFalse(service.hasGrant("s", "write_file:x"));
        String id3 = service.request("s", "y", "覆盖敏感文件：y", "write_file");
        service.settle(id3, true);
        assertFalse(service.hasGrant("s", "write_file:y"), "无放行键的确认不记入");
    }

    @Test
    void 放行集按会话隔离且删会话清理() {
        ShellConfirmService service = new ShellConfirmService(null);
        String id = service.request("s1", "c", "d", "write_file", "k1");
        service.settle(id, true);
        assertTrue(service.hasGrant("s1", "k1"));
        assertFalse(service.hasGrant("s2", "k1"), "其他会话不共享放行集");
        service.clearSession("s1");
        assertFalse(service.hasGrant("s1", "k1"), "删会话后放行记忆清理");
    }

    @Test
    void grantRound发通行证并放行已挂起项() throws Exception {
        ShellConfirmService service = new ShellConfirmService(null);
        String a = service.request("s", "cmd-a", "危险命令：cmd-a", "shell");
        CompletableFuture<Boolean> waiter = CompletableFuture.supplyAsync(() -> service.await(a, 5));
        Thread.sleep(100); // 等 await 进入阻塞
        assertFalse(service.roundAllowAll("s"));

        int settled = service.grantRound("s");
        assertEquals(1, settled, "已挂起的 pending 应被一并放行");
        assertTrue(service.roundAllowAll("s"));
        assertTrue(waiter.get(5, java.util.concurrent.TimeUnit.SECONDS), "挂起线程应被放行叫醒");

        service.clearRoundGrant("s");
        assertFalse(service.roundAllowAll("s"), "回合结束清理通行证");
    }
}
