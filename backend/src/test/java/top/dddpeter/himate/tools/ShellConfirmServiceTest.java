package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ShellConfirmService 单测：放行、拒绝、超时自动拒绝、未知 id、待确认列表。
 */
class ShellConfirmServiceTest {

    @Test
    void 放行后await返回true() {
        ShellConfirmService service = new ShellConfirmService();
        String id = service.request("ls -la");
        service.settle(id, true);
        assertTrue(service.await(id, 5));
    }

    @Test
    void 拒绝后await返回false() {
        ShellConfirmService service = new ShellConfirmService();
        String id = service.request("rm -rf ./build");
        service.settle(id, false);
        assertFalse(service.await(id, 5));
    }

    @Test
    void 超时自动拒绝() {
        ShellConfirmService service = new ShellConfirmService();
        String id = service.request("ping -n 9 127.0.0.1");
        long started = System.currentTimeMillis();
        assertFalse(service.await(id, 1), "未确认超时应拒绝");
        assertTrue(System.currentTimeMillis() - started >= 900, "应至少等待约 1s");
        assertTrue(service.pending().isEmpty(), "超时后清理待确认项");
    }

    @Test
    void 未知id返回false() {
        assertFalse(new ShellConfirmService().await("sh-nope", 1));
        assertFalse(new ShellConfirmService().settle("sh-nope", true));
    }

    @Test
    void 待确认列表展示命令与状态() {
        ShellConfirmService service = new ShellConfirmService();
        service.request("git status");
        List<Map<String, Object>> pending = service.pending();
        assertEquals(1, pending.size());
        assertEquals("git status", pending.get(0).get("command"));
        assertEquals("pending", pending.get(0).get("state"));
        assertTrue(String.valueOf(pending.get(0).get("id")).startsWith("sh-"));
    }

    @Test
    void 并发等待与回执正确配对() throws Exception {
        ShellConfirmService service = new ShellConfirmService();
        String id = service.request("echo hi");
        CompletableFuture<Boolean> waiter = CompletableFuture.supplyAsync(() -> service.await(id, 5));
        Thread.sleep(200);
        assertFalse(waiter.isDone(), "未回执时应阻塞");
        service.settle(id, true);
        assertTrue(waiter.get(), "回执后继续执行");
    }
}
