package top.dddpeter.himate.memory;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MemoryTools 文案与降级行为测试（stub 子类替代真实 HTTP client）。
 */
class MemoryToolsTest {

    /** 可控 stub：searchHits 控制召回结果，saveOk 控制保存成败。 */
    static class StubClient extends OpenVikingClient {
        List<OpenVikingClient.MemoryHit> searchHits = List.of();
        boolean saveOk = true;

        StubClient() {
            super("http://localhost:1", "", "test", 5);
        }

        @Override
        public List<OpenVikingClient.MemoryHit> search(String query) {
            return searchHits;
        }

        @Override
        public boolean save(String role, String content) {
            return saveOk;
        }
    }

    @Test
    void recallFormatsHitsWithScore() {
        StubClient client = new StubClient();
        client.searchHits = List.of(
                new OpenVikingClient.MemoryHit("viking://a", 0.91, "第一条记忆"),
                new OpenVikingClient.MemoryHit("viking://b", 0.42, "第二条记忆"));
        MemoryTools tools = new MemoryTools(client);
        String out = tools.recallSharedMemory("测试");
        assertTrue(out.contains("共享记忆命中 2 条"));
        assertTrue(out.contains("0.91"));
        assertTrue(out.contains("第一条记忆"));
        assertTrue(out.contains("第二条记忆"));
    }

    @Test
    void recallEmptyReturnsFriendlyMessage() {
        MemoryTools tools = new MemoryTools(new StubClient());
        assertEquals("共享记忆中没有找到相关内容。", tools.recallSharedMemory("测试"));
    }

    @Test
    void saveSuccessMessage() {
        MemoryTools tools = new MemoryTools(new StubClient());
        assertEquals("已保存到共享记忆。", tools.saveSharedMemory("团队偏好 A"));
    }

    @Test
    void saveFailureReturnsRetryHint() {
        StubClient client = new StubClient();
        client.saveOk = false;
        MemoryTools tools = new MemoryTools(client);
        assertTrue(tools.saveSharedMemory("团队偏好 A").contains("保存失败"));
    }

    @Test
    void disabledRuntimeReturnsEnableHintForBothTools() {
        StubClient client = new StubClient() {
            @Override
            public boolean isEnabled() {
                return false;
            }
        };
        MemoryTools tools = new MemoryTools(client);
        assertEquals(MemoryTools.NOT_ENABLED, tools.recallSharedMemory("任何问题"));
        assertEquals(MemoryTools.NOT_ENABLED, tools.saveSharedMemory("任何内容"));
    }
}
