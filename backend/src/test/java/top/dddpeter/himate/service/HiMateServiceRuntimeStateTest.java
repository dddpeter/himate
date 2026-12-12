package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 统一运行态登记表插话门禁（PLAN-UNIFIED-RUNTIME-STATE R6.2）：
 * interject 准入与 owner 校验改读登记表（runtimeStreams）——媒体回合（无 hub）期间
 * 观看端插话同样 NOT_OWNER、owner 受理挂队列（媒体链路无轮次消费，收尾走 undelivered）。
 */
class HiMateServiceRuntimeStateTest {

    /** 构造全 mock 依赖的 HiMateService（interject 链路只碰 registry/roundTracker/登记表）。 */
    private HiMateService newService(AssistantRegistry registry) {
        return new HiMateService(registry,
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
                new StopSignalRegistry(),
                new top.dddpeter.himate.llm.LlmStreamCancellation(),
                new top.dddpeter.himate.config.AgentTuningSettings(
                        Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), 0.5, 0.2, 0.2, 0.0, 8, 15, 25, false),
                Mockito.mock(top.dddpeter.himate.chat.ChatModeService.class),
                Mockito.mock(top.dddpeter.himate.cron.CronManager.class),
                Mockito.mock(top.dddpeter.himate.tools.ShellConfirmService.class),
                new MockEnvironment());
    }

    /** 真实 AssistantRegistry（插话队列/闸门真实语义）——复用 AssistantRegistryTest 的 mock 构造法。 */
    private AssistantRegistry newRegistry() {
        return new AssistantRegistry(newRegistryModelFactory(),
                new top.dddpeter.himate.llm.LlmStreamCancellation(),
                Mockito.mock(top.dddpeter.himate.config.AiConfig.class),
                Mockito.mock(ModelProfileCatalog.class),
                Mockito.mock(top.dddpeter.himate.config.McpManager.class),
                null,
                Mockito.mock(org.springframework.beans.factory.ObjectProvider.class),
                Mockito.mock(org.springframework.beans.factory.ObjectProvider.class),
                Mockito.mock(top.dddpeter.himate.memory.UserMemoryStore.class),
                Mockito.mock(top.dddpeter.himate.memory.UserMemoryTools.class),
                Mockito.mock(top.dddpeter.himate.project.ProjectDocsReader.class),
                Mockito.mock(top.dddpeter.himate.skills.SkillRegistry.class),
                Mockito.mock(top.dddpeter.himate.skills.SkillTools.class),
                Mockito.mock(top.dddpeter.himate.tools.ShellTools.class),
                Mockito.mock(top.dddpeter.himate.tools.FileTools.class),
                Mockito.mock(top.dddpeter.himate.tools.DocumentTools.class),
                Mockito.mock(top.dddpeter.himate.tools.TodoTools.class),
                Mockito.mock(top.dddpeter.himate.web.WebFetchTools.class),
                Mockito.mock(top.dddpeter.himate.tools.ImageTools.class),
                Mockito.mock(top.dddpeter.himate.coupon.CouponTools.class),
                Mockito.mock(top.dddpeter.himate.cron.CronTools.class),
                Mockito.mock(top.dddpeter.himate.memory.FileChatMemoryStore.class),
                Mockito.mock(top.dddpeter.himate.memory.MemoryCheckpointStore.class),
                Mockito.mock(top.dddpeter.himate.memory.HistoryRecallTools.class),
                new AgentRoundTracker(),
                new top.dddpeter.himate.config.AgentTuningSettings(
                        Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), 0.5, 0.2, 0.2, 0.0, 8, 15, 25, false),
                Mockito.mock(top.dddpeter.himate.db.AgentTurnStore.class),
                Mockito.mock(top.dddpeter.himate.chat.ChatModeService.class),
                Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class),
                new MockEnvironment());
    }

    private top.dddpeter.himate.config.ModelFactory newRegistryModelFactory() {
        // ModelFactory 构造不含网络副作用（demo 档案判定走 aiConfig.defaultProfile()=null）
        return new top.dddpeter.himate.config.ModelFactory(
                new top.dddpeter.himate.llm.LlmStreamCancellation(),
                Mockito.mock(top.dddpeter.himate.config.AiConfig.class),
                null,
                null,
                "http://hqai.example/passthrough", "", "", true);
    }

    // ==================== interject 门禁对齐登记表（R6.2） ====================

    @Test
    void 媒体回合期观看端插话NOT_OWNER() {
        HiMateService svc = newService(newRegistry());
        // 媒体回合登记：owner=device-A（无 hub——媒体回合不建 hub，这正是旧行为漏判的形态）
        svc.beginRuntimeStreamForTest("s-media", "device-A", "media");
        Map<String, Object> res = svc.interject("s-media", "补充：改成晚上场景", "device-B");
        assertEquals("NOT_OWNER", res.get("error"), "媒体回合运行期间观看端插话必须拒 NOT_OWNER（登记表为准）");
        assertFalse((Boolean) res.get("ok"));
    }

    @Test
    void 媒体回合期owner插话受理() {
        AssistantRegistry registry = newRegistry();
        HiMateService svc = newService(registry);
        registry.openInterjectionGate("s-media2");
        svc.beginRuntimeStreamForTest("s-media2", "device-A", "media");
        Map<String, Object> res = svc.interject("s-media2", "补充：改成晚上场景", "device-A");
        assertTrue((Boolean) res.get("ok"), "owner 在媒体回合期间插话必须受理（挂队列，收尾走 undelivered）");
        assertEquals(1, registry.pendingInterjectionCount("s-media2"), "受理后挂在插话队列上");
    }

    @Test
    void 无活跃回合插话NO_ACTIVE_STREAM() {
        HiMateService svc = newService(newRegistry());
        // 登记表空（旧行为 hub==null → NO_ACTIVE_STREAM；新行为登记表空 → 同语义）
        Map<String, Object> res = svc.interject("s-idle", "补充指示", "device-A");
        assertEquals("NO_ACTIVE_STREAM", res.get("error"));
        assertFalse((Boolean) res.get("ok"));
    }

    @Test
    void 已叫停余热流插话NO_ACTIVE_STREAM() {
        HiMateService svc = newService(newRegistry());
        HiMateService.RuntimeEntry entry = svc.beginRuntimeStreamForTest("s-stopped", "device-A", "chat");
        entry.stoppedAtStamp(); // 用户已叫停 → 余热态
        Map<String, Object> res = svc.interject("s-stopped", "补充指示", "device-A");
        assertEquals("NO_ACTIVE_STREAM", res.get("error"), "余热流不接受插话（幽灵流不该再被牵引）");
    }

    @Test
    void chat流观看端插话NOT_OWNER_登记表为准() {
        HiMateService svc = newService(newRegistry());
        svc.beginRuntimeStreamForTest("s-chat", "device-A", "chat");
        Map<String, Object> res = svc.interject("s-chat", "补充指示", "device-B");
        assertEquals("NOT_OWNER", res.get("error"), "chat 流同样按登记表 owner 判定（与 hub.ownerId 语义等价）");
    }

    @Test
    void 无头旧端owner空白放行() {
        AssistantRegistry registry = newRegistry();
        HiMateService svc = newService(registry);
        registry.openInterjectionGate("s-legacy");
        HiMateService.RuntimeEntry entry = svc.beginRuntimeStreamForTest("s-legacy", "", "chat");
        assertEquals("", entry.ownerId, "登记时 ownerId 空白规范化");
        Map<String, Object> res = svc.interject("s-legacy", "补充指示", "device-B");
        assertTrue((Boolean) res.get("ok"), "owner 未声明身份（无头旧端/渠道）放行——兼容旧语义");
    }
}
