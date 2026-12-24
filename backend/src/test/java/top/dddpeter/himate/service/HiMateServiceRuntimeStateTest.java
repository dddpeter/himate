package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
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

    /** 真实 AssistantRegistry（插话队列/闸门真实语义）——复用 AssistantRegistryTest 的 mock 构造法。 */
    private AssistantRegistry newRegistry() {
        return new AssistantRegistry(newRegistryModelFactory(),
                new top.dddpeter.himate.llm.LlmStreamCancellation(),
                Mockito.mock(top.dddpeter.himate.config.AiConfig.class),
                Mockito.mock(ModelProfileCatalog.class),
                Mockito.mock(top.dddpeter.himate.config.McpManager.class),
                null,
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
                Mockito.mock(top.dddpeter.himate.tools.GitTools.class),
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
                null,
                new MockEnvironment(),
                null);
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
    void 收尾期条目插话CLOSING() {
        // 收尾期降级排队（PLAN-STOP-INTERJECT-QUEUE-UX B2）：done/error 终态已发出
        // （detach 开工 markClosing），登记表出表放锁之前的窗口内——插话既送不到模型
        // （无下一轮）、undelivered 也已摘发完毕，受理只会让气泡黑洞挂起。单独返回
        // CLOSING（与无活跃流的 NO_ACTIVE_STREAM 区分），前端据此直接入箱带原气泡 id，
        // 不再落回普通发送撞锁（那条路径会删占位气泡再补一条，闪屏根因）
        AssistantRegistry registry = newRegistry();
        HiMateService svc = newService(registry);
        registry.openInterjectionGate("s-closing"); // 闸门未关（detach 未走到关闸），正是竞态窗口形态
        HiMateService.RuntimeEntry entry = svc.beginRuntimeStreamForTest("s-closing", "device-A", "chat");
        entry.markClosing();
        Map<String, Object> res = svc.interject("s-closing", "补充指示", "device-A");
        assertEquals("CLOSING", res.get("error"), "收尾期条目（closing）不接受插话——返回 CLOSING 让前端直接入箱");
        assertEquals(0, registry.pendingInterjectionCount("s-closing"), "插话不得入队（黑洞预防）");
    }

    @Test
    void 收尾期标记幂等且载荷透出() {
        HiMateService.RuntimeEntry entry = new HiMateService.RuntimeEntry("owner-1", "chat", 1, "消息");
        assertFalse(entry.isClosing(), "运行中未收尾");
        entry.markClosing();
        entry.markClosing(); // 幂等：重复置位无害
        assertTrue(entry.isClosing());
        Map<String, HiMateService.RuntimeEntry> streams = new java.util.LinkedHashMap<>();
        streams.put("sess-closing", entry);
        List<Map<String, Object>> payloads = HiMateService.runtimeStreamPayloads(streams, false);
        assertEquals(1, payloads.size(), "收尾期条目仍在活跃列表（前端排队轮询需要看到条目何时消失）");
        assertEquals(Boolean.TRUE, payloads.get(0).get("closing"), "载荷必须透出 closing 标记（前端 ownerBusy 判定排除依据）");
        assertFalse(payloads.get(0).containsKey("stopped"), "收尾期 ≠ 已叫停，stopped 标记不得误带");
    }

    @Test
    void 终态前置标记空安全与幂等() {
        // PLAN-INTERJECT-TAIL-QUEUE：终态事件发送前 markClosingQuietly 前置置位——
        // rtEntry 快照可能为 null（登记早于条目入表的窗口），null 必须安全跳过不抛
        HiMateService.markClosingQuietly(null);
        HiMateService.RuntimeEntry entry = new HiMateService.RuntimeEntry("owner-1", "chat", 1, "消息");
        HiMateService.markClosingQuietly(entry);
        HiMateService.markClosingQuietly(entry); // 重复调用幂等（detach 后续再置位无害）
        assertTrue(entry.isClosing(), "终态前置标记必须生效");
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
