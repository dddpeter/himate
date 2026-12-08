package top.dddpeter.himate.config;

import dev.langchain4j.mcp.client.McpClient;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.net.ConnectException;
import java.util.List;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** McpManager 单元测试：错误摘要 + 定向启停（disableOne/removeServer 的快照操作语义）。 */
class McpManagerTest {

    @Test
    void 错误摘要取最内层原因() {
        Exception wrapped = new ExecutionException(new ConnectException("Connection refused"));
        assertEquals("ConnectException: Connection refused", McpManager.describe(wrapped));
    }

    @Test
    void 无消息时退回异常类型() {
        assertEquals("IllegalStateException", McpManager.describe(new IllegalStateException()));
        assertEquals("未知错误", McpManager.describe(null));
    }

    // ==================== 定向启停：只动目标，其余客户端不受牵连 ====================

    /** 双假客户端夹具：a=stdio 已连接，b=http 已连接，均来自用户级配置。 */
    private record Fixture(McpManager manager, McpClient a, McpClient b) {
        static Fixture create() {
            McpClient a = Mockito.mock(McpClient.class);
            Mockito.when(a.key()).thenReturn("a");
            McpClient b = Mockito.mock(McpClient.class);
            Mockito.when(b.key()).thenReturn("b");
            List<McpManager.ServerStatus> statuses = List.of(
                    new McpManager.ServerStatus("a", "stdio", null, "npx -y x",
                            true, true, 3, List.of("t1"), null, "C:/u/mcp.json"),
                    new McpManager.ServerStatus("b", "http", "http://x/mcp", null,
                            true, true, 1, List.of("t2"), null, "C:/u/mcp.json"));
            return new Fixture(
                    new McpManager(new McpManager.Snapshot(new McpClients(List.of(a, b)), null, statuses, 0L)),
                    a, b);
        }
    }

    @Test
    void disableOne只摘除目标客户端且状态改为已禁用() throws Exception {
        Fixture fx = Fixture.create();
        McpManager.ServerStatus st = fx.manager().disableOne("a");
        assertFalse(st.enabled());
        assertFalse(st.connected());
        assertEquals("a", st.name());
        assertEquals(List.of("b"), fx.manager().clients().list().stream().map(McpClient::key).toList());
        assertEquals(2, fx.manager().statuses().size());
        assertTrue(fx.manager().statuses().stream()
                .filter(s -> s.name().equals("a")).allMatch(s -> !s.enabled() && !s.connected()));
        assertTrue(fx.manager().statuses().stream()
                .filter(s -> s.name().equals("b")).allMatch(McpManager.ServerStatus::connected));
        // 旧客户端异步关闭：限时等待虚拟线程完成
        Mockito.verify(fx.a(), Mockito.timeout(2000)).close();
    }

    @Test
    void disableOne对不存在的server幂等() {
        Fixture fx = Fixture.create();
        assertNull(fx.manager().disableOne("ghost"));
        assertEquals(2, fx.manager().statuses().size());
        assertEquals(2, fx.manager().clients().list().size());
    }

    @Test
    void removeServer把客户端与状态条目一并移除() throws Exception {
        Fixture fx = Fixture.create();
        fx.manager().removeServer("a");
        assertEquals(List.of("b"), fx.manager().clients().list().stream().map(McpClient::key).toList());
        assertEquals(List.of("b"), fx.manager().statuses().stream()
                .map(McpManager.ServerStatus::name).toList());
        Mockito.verify(fx.a(), Mockito.timeout(2000)).close();
    }

    @Test
    void removeServer对不存在的server幂等() throws Exception {
        Fixture fx = Fixture.create();
        fx.manager().removeServer("ghost");
        assertEquals(2, fx.manager().statuses().size());
        assertEquals(2, fx.manager().clients().list().size());
        Mockito.verify(fx.a(), Mockito.never()).close();
    }
}
