package top.dddpeter.himate.channel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lark.oapi.event.cardcallback.model.CallBackAction;
import com.lark.oapi.event.cardcallback.model.CallBackContext;
import com.lark.oapi.event.cardcallback.model.CallBackOperator;
import com.lark.oapi.event.cardcallback.model.P2CardActionTrigger;
import com.lark.oapi.event.cardcallback.model.P2CardActionTriggerData;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 飞书确认卡片交互单测（PLAN 飞书确认按钮）：
 * ①卡片 JSON 在确认提示行下渲染批准/拒绝按钮，value 带 confirmId；
 * ②卡片回调解析 value → settle 审批（与桌面端同一条链路）；
 * ③操作者 openId 不在白名单时拒绝回执（防群内他人批准）。
 */
class FeishuCardConfirmActionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // ==================== 卡片 JSON ====================

    @Test
    void 确认提示行下渲染批准与拒绝按钮且value带confirmId() throws Exception {
        FeishuCardJson.PanelState st = new FeishuCardJson.PanelState(
                List.of(), List.of(), null, null, "", false,
                "⚠ 等待确认：删除文件 build/x", null, List.of(), "sh-12345");
        String card = FeishuCardJson.refreshCard("思考中", "面板", st, "", false);
        JsonNode root = MAPPER.readTree(card);
        assertNotNull(root);
        assertTrue(card.contains("\"himateConfirmId\":\"sh-12345\""), "按钮 value 带 confirmId: " + card);
        assertTrue(card.contains("\"himateConfirmAction\":\"approve\""), "批准按钮: " + card);
        assertTrue(card.contains("\"himateConfirmAction\":\"reject\""), "拒绝按钮: " + card);
        assertTrue(card.contains("批准") && card.contains("拒绝"), "按钮文案");
    }

    @Test
    void 无confirmId时不渲染确认按钮() throws Exception {
        FeishuCardJson.PanelState st = new FeishuCardJson.PanelState(
                List.of(), List.of(), null, null, "", false,
                "⚠ 等待确认：删除文件 build/x", null, List.of());
        String card = FeishuCardJson.refreshCard("思考中", "面板", st, "", false);
        assertFalse(card.contains("himateConfirmId"), "无 confirmId 不出按钮: " + card);
        assertTrue(card.contains("等待确认"), "提示行仍在");
    }

    @Test
    void 按钮text必须是plain_text对象而非裸字符串() throws Exception {
        // 回归：裸字符串 text 会让飞书以 code=10002（failed to unmarshal for BaseText）整卡拒收，
        // 表现为确认卡永远弹不出来、用户只能等超时被拒。
        FeishuCardJson.PanelState st = new FeishuCardJson.PanelState(
                List.of(), List.of(), null, null, "", false,
                "⚠ 等待确认：删除文件 build/x", null, List.of(), "sh-12345");
        String card = FeishuCardJson.refreshCard("思考中", "面板", st, "", false);
        JsonNode root = MAPPER.readTree(card);
        JsonNode approve = findButton(root, "批准");
        assertNotNull(approve, "应存在批准按钮: " + card);
        JsonNode text = approve.get("text");
        assertNotNull(text, "按钮需带 text 字段: " + card);
        assertTrue(text.isObject(), "button.text 必须是对象而非裸字符串: " + card);
        assertEquals("plain_text", text.path("tag").asText(), "button.text.tag: " + card);
        assertEquals("批准", text.path("content").asText(), "button.text.content: " + card);
    }

    /** 在卡片 JSON 树里按按钮文案定位 button 节点。 */
    private static JsonNode findButton(JsonNode node, String label) {
        if (node == null || node.isMissingNode()) {
            return null;
        }
        if (node.isObject()) {
            if ("button".equals(node.path("tag").asText())
                    && label.equals(node.path("text").path("content").asText())) {
                return node;
            }
        }
        if (node.isArray()) {
            for (JsonNode child : node) {
                JsonNode hit = findButton(child, label);
                if (hit != null) {
                    return hit;
                }
            }
        } else if (node.isObject()) {
            for (java.util.Iterator<JsonNode> it = node.elements(); it.hasNext();) {
                JsonNode hit = findButton(it.next(), label);
                if (hit != null) {
                    return hit;
                }
            }
        }
        return null;
    }

    // ==================== 回调解析 ====================

    @Test
    void 回调解析value并settle批准() {
        FakeConfirmService cs = new FakeConfirmService();
        FeishuChannel channel = new FeishuChannel(new FeishuSettingsStub(List.of("ou_user1")));
        channel.setConfirmService(cs);
        channel.onCardAction(event("sh-9", "approve", "ou_user1", "oc_chat"));
        assertEquals("sh-9", cs.settledId.get());
        assertEquals(Boolean.TRUE, cs.settledApprove.get());
    }

    @Test
    void 回调解析value并settle拒绝() {
        FakeConfirmService cs = new FakeConfirmService();
        FeishuChannel channel = new FeishuChannel(new FeishuSettingsStub(List.of("ou_user1")));
        channel.setConfirmService(cs);
        channel.onCardAction(event("sh-9", "reject", "ou_user1", "oc_chat"));
        assertEquals("sh-9", cs.settledId.get());
        assertEquals(Boolean.FALSE, cs.settledApprove.get());
    }

    @Test
    void 操作者不在白名单则拒绝回执() {
        FakeConfirmService cs = new FakeConfirmService();
        FeishuChannel channel = new FeishuChannel(new FeishuSettingsStub(List.of("ou_allowed")));
        channel.setConfirmService(cs);
        channel.onCardAction(event("sh-9", "approve", "ou_intruder", "oc_chat"));
        assertNull(cs.settledId.get(), "非白名单操作者不得批准");
    }

    @Test
    void 白名单操作者可批准() {
        FakeConfirmService cs = new FakeConfirmService();
        FeishuChannel channel = new FeishuChannel(new FeishuSettingsStub(List.of("ou_allowed")));
        channel.setConfirmService(cs);
        channel.onCardAction(event("sh-9", "approve", "ou_allowed", "oc_chat"));
        assertEquals("sh-9", cs.settledId.get());
    }

    @Test
    void 非确认按钮事件被忽略() {
        FakeConfirmService cs = new FakeConfirmService();
        FeishuChannel channel = new FeishuChannel(new FeishuSettingsStub());
        channel.setConfirmService(cs);
        P2CardActionTrigger ev = event("sh-9", "approve", "ou_user1", "oc_chat");
        ev.getEvent().getAction().setValue(Map.of("other", "x"));
        channel.onCardAction(ev);
        assertNull(cs.settledId.get(), "无 himateConfirmId 不处理");
    }

    @Test
    void 空白名单一律拒绝回执() {
        FakeConfirmService cs = new FakeConfirmService();
        FeishuChannel channel = new FeishuChannel(new FeishuSettingsStub());
        channel.setConfirmService(cs);
        channel.onCardAction(event("sh-9", "approve", "ou_user1", "oc_chat"));
        assertNull(cs.settledId.get(), "未配置白名单时不得放行任何卡片回执");
    }

    @Test
    void operator缺失不崩且拒绝回执() {
        FakeConfirmService cs = new FakeConfirmService();
        FeishuChannel channel = new FeishuChannel(new FeishuSettingsStub(List.of("ou_allowed")));
        channel.setConfirmService(cs);
        P2CardActionTrigger ev = event("sh-9", "approve", "ou_allowed", "oc_chat");
        ev.getEvent().setOperator(null);
        channel.onCardAction(ev);
        assertNull(cs.settledId.get(), "operator 缺失不得放行");
    }

    // ==================== 辅助 ====================

    private static P2CardActionTrigger event(String confirmId, String action, String openId, String chatId) {
        CallBackAction cbAction = new CallBackAction();
        cbAction.setValue(Map.of("himateConfirmId", confirmId, "himateConfirmAction", action));
        CallBackOperator op = new CallBackOperator();
        op.setOpenId(openId);
        CallBackContext ctx = new CallBackContext();
        ctx.setOpenChatId(chatId);
        P2CardActionTriggerData data = new P2CardActionTriggerData();
        data.setAction(cbAction);
        data.setOperator(op);
        data.setContext(ctx);
        P2CardActionTrigger ev = new P2CardActionTrigger();
        ev.setEvent(data);
        return ev;
    }

    /** 记录 settle 调用的假审批服务（ShellConfirmService 非 final，settle 可覆写）。 */
    static class FakeConfirmService extends top.dddpeter.himate.tools.ShellConfirmService {
        final AtomicReference<String> settledId = new AtomicReference<>();
        final AtomicReference<Boolean> settledApprove = new AtomicReference<>();

        FakeConfirmService() {
            super(null);
        }

        @Override
        public boolean settle(String id, boolean approve) {
            settledId.set(id);
            settledApprove.set(approve);
            return true;
        }
    }

    /** 极简配置桩（只回 allowedSenderIds）。 */
    static class FeishuSettingsStub extends FeishuSettings {
        private final List<String> senders;

        FeishuSettingsStub() {
            this(List.of());
        }

        FeishuSettingsStub(List<String> senders) {
            super(tmpConfigPath(), false, "", "");
            this.senders = senders;
        }

        /** 临时配置文件路径（桩构造会读盘；用 @TempDir 风格的固定临时路径即可，读不到则回退默认配置）。 */
        private static String tmpConfigPath() {
            try {
                java.nio.file.Path p = java.nio.file.Files.createTempFile("feishu-stub", ".json");
                p.toFile().deleteOnExit();
                return p.toString();
            } catch (java.io.IOException e) {
                return "feishu-stub.json";
            }
        }

        @Override
        public Config current() {
            return new Config(true, "app", "secret", true, false, senders, List.of());
        }
    }
}
