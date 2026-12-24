package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 会话连线窗口计数（窗口在场表，2026-12-10）：/chat/presence 心跳登记/续期 +
 * TTL 惰性收割 + 同窗口去重 + clientId 缺失不登记 + deleteSession 级联清理。
 * 口径：桌面端 Web 窗口（每窗口/标签独立 clientId），含当前窗口自己。
 */
class HiMateServicePresenceTest {

    /** 构造全 mock 依赖的 HiMateService（presence 链路只碰内存表，不触任何 mock）。 */
    private HiMateService newService() {
        return new HiMateService(Mockito.mock(AssistantRegistry.class),
                Mockito.mock(top.dddpeter.himate.config.ModelFactory.class),
                Mockito.mock(top.dddpeter.himate.config.AiConfig.class),
                Mockito.mock(ModelProfileCatalog.class),
                Mockito.mock(top.dddpeter.himate.tools.DocumentTools.class),
                Mockito.mock(top.dddpeter.himate.tools.FileStorageService.class),
                Mockito.mock(top.dddpeter.himate.tools.MediaTools.class),
                Mockito.mock(top.dddpeter.himate.memory.SessionMessageStore.class),
                Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class),
                new AgentRoundTracker(),
                Mockito.mock(top.dddpeter.himate.db.AgentTurnStore.class),
                Mockito.mock(top.dddpeter.himate.db.TodoStore.class),
                Mockito.mock(top.dddpeter.himate.tools.TodoTools.class),
                new StopSignalRegistry(),
                new top.dddpeter.himate.llm.LlmStreamCancellation(),
                new top.dddpeter.himate.config.AgentTuningSettings(
                        Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), 0.5, 0.2, 0.2, 0.0, 8, 15, 25, false),
                Mockito.mock(top.dddpeter.himate.chat.ChatModeService.class),
                Mockito.mock(top.dddpeter.himate.chat.PlanArchiveService.class),
                Mockito.mock(top.dddpeter.himate.service.TopicDriftService.class),
                Mockito.mock(top.dddpeter.himate.cron.CronManager.class),
                Mockito.mock(top.dddpeter.himate.tools.ShellConfirmService.class),
                null,
                null,
                null,
                new MockEnvironment());
    }

    @Test
    void 心跳登记多窗口计数含本窗口() {
        HiMateService service = newService();
        assertEquals(1, ((Number) service.sessionPresence("s1", "client-A").get("count")).intValue());
        assertEquals(2, ((Number) service.sessionPresence("s1", "client-B").get("count")).intValue());
        assertEquals(3, ((Number) service.sessionPresence("s1", "client-C").get("count")).intValue());
    }

    @Test
    void 同窗口重复心跳不重复计数() {
        HiMateService service = newService();
        service.sessionPresence("s1", "client-A");
        service.sessionPresence("s1", "client-B");
        // 3s 轮询场景：同一 clientId 反复续期只算一个窗口
        for (int i = 0; i < 5; i++) {
            service.sessionPresence("s1", "client-A");
        }
        assertEquals(2, ((Number) service.sessionPresence("s1", "client-A").get("count")).intValue());
    }

    @Test
    void clientId缺失不登记但仍返回当前计数() {
        HiMateService service = newService();
        service.sessionPresence("s1", "client-A");
        // 旧端/异常请求无 X-Client-Id：不污染在场表（污染会让计数虚高且永不过期）
        assertEquals(1, ((Number) service.sessionPresence("s1", null).get("count")).intValue());
        assertEquals(1, ((Number) service.sessionPresence("s1", "  ").get("count")).intValue());
    }

    @Test
    void ttl过期窗口掉线再心跳恢复() throws Exception {
        HiMateService service = newService();
        service.presenceTtlMs = 10; // 单测调短（生产 15s = 3s 心跳 × 5 次容错）
        service.sessionPresence("s1", "client-A");
        service.sessionPresence("s1", "client-B");
        assertEquals(2, ((Number) service.sessionPresence("s1", "client-A").get("count")).intValue());
        // 心跳停超过 TTL → 惰性收割掉线；count 判定精度为毫秒，sleep 30ms 必然过期
        Thread.sleep(30);
        Map<String, Object> stale = service.sessionPresence("s1", null);
        assertEquals(0, ((Number) stale.get("count")).intValue());
        // 空表顺手摘键（防泄漏），重新心跳立即恢复
        assertTrue(service.sessionPresence("s1", "client-A").containsKey("count"));
        assertEquals(1, ((Number) service.sessionPresence("s1", "client-A").get("count")).intValue());
    }

    @Test
    void 各会话在场互不串扰() {
        HiMateService service = newService();
        service.sessionPresence("s1", "client-A");
        service.sessionPresence("s2", "client-B");
        service.sessionPresence("s2", "client-C");
        // 查计数用 null（不带 clientId 的调用不登记，纯读）——带 clientId 会把自己也登进去
        assertEquals(1, ((Number) service.sessionPresence("s1", null).get("count")).intValue());
        assertEquals(2, ((Number) service.sessionPresence("s2", null).get("count")).intValue());
        // 未见过的会话为 0（刚打开会话的首拉瞬间）
        assertEquals(0, ((Number) service.sessionPresence("s3", null).get("count")).intValue());
    }

    @Test
    void 删除会话级联清理在场表() {
        HiMateService service = newService();
        service.sessionPresence("s1", "client-A");
        assertEquals(1, ((Number) service.sessionPresence("s1", null).get("count")).intValue());
        service.deleteSession("s1");
        // null 纯读：deleteSession 级联清理后为 0（带 clientId 会重新登记自己）
        assertEquals(0, ((Number) service.sessionPresence("s1", null).get("count")).intValue());
    }
}
