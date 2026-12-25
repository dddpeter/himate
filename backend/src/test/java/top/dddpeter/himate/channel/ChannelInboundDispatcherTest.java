package top.dddpeter.himate.channel;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ChannelInboundDispatcher 纯逻辑单测：频道命令解析（PLAN-FEISHU-UPGRADE §二.1）。 */
class ChannelInboundDispatcherTest {

    @Test
    void 停止命令中英文与斜杠前缀() {
        assertEquals("stop", ChannelInboundDispatcher.parseCommand("停止"));
        assertEquals("stop", ChannelInboundDispatcher.parseCommand("stop"));
        assertEquals("stop", ChannelInboundDispatcher.parseCommand("STOP"));
        assertEquals("stop", ChannelInboundDispatcher.parseCommand("/停止"));
        assertEquals("stop", ChannelInboundDispatcher.parseCommand(" /Stop "));
    }

    @Test
    void 状态命令中英文与斜杠前缀() {
        assertEquals("status", ChannelInboundDispatcher.parseCommand("状态"));
        assertEquals("status", ChannelInboundDispatcher.parseCommand("status"));
        assertEquals("status", ChannelInboundDispatcher.parseCommand("/状态"));
        assertEquals("status", ChannelInboundDispatcher.parseCommand(" /STATUS "));
    }

    @Test
    void 新会话命令中英文与斜杠前缀() {
        assertEquals("new", ChannelInboundDispatcher.parseCommand("新会话"));
        assertEquals("new", ChannelInboundDispatcher.parseCommand("/new"));
        assertEquals("new", ChannelInboundDispatcher.parseCommand(" /NEW "));
        assertNull(ChannelInboundDispatcher.parseCommand("帮我新建一个表格"), "带前后文的不是命令");
    }

    @Test
    void 非命令返回null() {
        assertNull(ChannelInboundDispatcher.parseCommand(null));
        assertNull(ChannelInboundDispatcher.parseCommand(""));
        assertNull(ChannelInboundDispatcher.parseCommand("   "));
        assertNull(ChannelInboundDispatcher.parseCommand("停止一下这个任务"));
        assertNull(ChannelInboundDispatcher.parseCommand("stop the server"));
        assertNull(ChannelInboundDispatcher.parseCommand("帮我看看状态页"));
        assertNull(ChannelInboundDispatcher.parseCommand("/stop extra"));
    }

    // ==================== 确认回复（2026-12-25 退化方案：回复「批准/拒绝」文本回执） ====================

    @Test
    void 确认回复词解析() {
        assertEquals(Boolean.TRUE, ChannelInboundDispatcher.parseConfirmReply("批准"));
        assertEquals(Boolean.TRUE, ChannelInboundDispatcher.parseConfirmReply(" 同意 "));
        assertEquals(Boolean.TRUE, ChannelInboundDispatcher.parseConfirmReply("/approve"));
        assertEquals(Boolean.TRUE, ChannelInboundDispatcher.parseConfirmReply("YES"));
        assertEquals(Boolean.FALSE, ChannelInboundDispatcher.parseConfirmReply("拒绝"));
        assertEquals(Boolean.FALSE, ChannelInboundDispatcher.parseConfirmReply("否决"));
        assertEquals(Boolean.FALSE, ChannelInboundDispatcher.parseConfirmReply("/reject"));
        assertEquals(Boolean.FALSE, ChannelInboundDispatcher.parseConfirmReply("No"));
    }

    @Test
    void 非确认回复不拦截() {
        // 含前后文的不算确认回复——否则正常聊天被吞掉，模型收不到
        assertNull(ChannelInboundDispatcher.parseConfirmReply(null));
        assertNull(ChannelInboundDispatcher.parseConfirmReply(""));
        assertNull(ChannelInboundDispatcher.parseConfirmReply("帮我批准这个文件"));
        assertNull(ChannelInboundDispatcher.parseConfirmReply("批准一下"));
        assertNull(ChannelInboundDispatcher.parseConfirmReply("我拒绝这个方案"));
        assertNull(ChannelInboundDispatcher.parseConfirmReply("好的"));
    }

    @Test
    void 确认回执白名单与入站同口径() {
        // 空白名单：只放行单聊；群聊必须配白名单（入站空白名单放行 @我 的群消息，
        // 此处若也放行，群里任何人 @机器人 发「批准」就能批准 gitCommit）
        assertTrue(ChannelInboundDispatcher.confirmReplyAllowed("ou_any", "p2p", java.util.Set.of()));
        assertFalse(ChannelInboundDispatcher.confirmReplyAllowed("ou_any", "group", java.util.Set.of()));
        assertFalse(ChannelInboundDispatcher.confirmReplyAllowed("ou_any", "group", null));
        // 配了白名单：按 openId 判（大小写不敏感），单聊群聊一视同仁
        assertTrue(ChannelInboundDispatcher.confirmReplyAllowed("ou_me", "group", java.util.Set.of("ou_me")));
        assertTrue(ChannelInboundDispatcher.confirmReplyAllowed("OU_ME", "p2p", java.util.Set.of("ou_me")));
        assertFalse(ChannelInboundDispatcher.confirmReplyAllowed("ou_other", "p2p", java.util.Set.of("ou_me")));
        assertFalse(ChannelInboundDispatcher.confirmReplyAllowed(null, "p2p", java.util.Set.of("ou_me")));
    }

    @Test
    void 补投递单条直发不加头部() {
        String batch = ChannelInboundDispatcher.buildCatchUpBatch(List.of(
                new FeishuChannel.HistoryMessage("om_2", 2L, "ou_a", "帮我查下天气", null, null)));
        assertEquals("帮我查下天气", batch);
    }

    @Test
    void 补投递多条加头部与列表() {
        String batch = ChannelInboundDispatcher.buildCatchUpBatch(List.of(
                new FeishuChannel.HistoryMessage("om_1", 1L, "ou_a", "第一条", null, null),
                new FeishuChannel.HistoryMessage("om_2", 2L, "ou_a", "第二条", null, null)));
        assertTrue(batch.startsWith("[飞书补投递：距上次处理新增 2 条]"), batch);
        assertTrue(batch.contains("\n- 第一条"));
        assertTrue(batch.contains("\n- 第二条"));
    }

    @Test
    void 补投递超上限保留最新并注明省略() {
        List<FeishuChannel.HistoryMessage> missed = new java.util.ArrayList<>();
        for (int i = 1; i <= 60; i++) {
            missed.add(new FeishuChannel.HistoryMessage("om_" + i, i, "ou_a", "消息" + i, null, null));
        }
        String batch = ChannelInboundDispatcher.buildCatchUpBatch(missed);
        assertTrue(batch.contains("新增 60 条"), batch);
        assertTrue(batch.contains("最早 10 条已省略，以下为最新 50 条"), batch);
        assertFalse(batch.contains("消息10\n") && batch.contains("- 消息1\n"), "最旧的应被省略");
        assertTrue(batch.contains("- 消息60"), "最新的保留");
    }

    // ==================== 多附件（DESIGN-FEISHU-ATTACHMENTS §三） ====================

    @Test
    void 附件门禁群聊未at机器人时不下载() {
        assertFalse(ChannelInboundDispatcher.shouldDownloadAttachments("group", false));
    }

    @Test
    void 附件门禁群聊at机器人时下载() {
        assertTrue(ChannelInboundDispatcher.shouldDownloadAttachments("group", true));
    }

    @Test
    void 附件门禁私聊恒下载() {
        assertTrue(ChannelInboundDispatcher.shouldDownloadAttachments("p2p", false));
    }

    @Test
    void 附件提示文案按原因区分() {
        assertTrue(ChannelInboundDispatcher.attachmentNote(
                AttachmentDownloadResult.tooLarge("a.zip")).contains("25MB"));
        assertTrue(ChannelInboundDispatcher.attachmentNote(
                AttachmentDownloadResult.failed("权限")).contains("下载失败"));
        assertTrue(ChannelInboundDispatcher.attachmentNote(
                AttachmentDownloadResult.failed("权限")).contains("权限"));
        assertFalse(ChannelInboundDispatcher.attachmentNote(
                AttachmentDownloadResult.tooLarge("a.zip")).contains("下载失败"),
                "超限与下载失败文案必须可区分（验收标准 8）");
    }

    @Test
    void 超限提示带文件名() {
        assertTrue(ChannelInboundDispatcher.attachmentNote(
                AttachmentDownloadResult.tooLarge("季度报告.zip")).contains("季度报告.zip"));
    }

    @Test
    void 类型不支持与保存失败各有文案() {
        assertTrue(ChannelInboundDispatcher.attachmentNote(
                AttachmentDownloadResult.unsupportedType("a.exe", "application/x-msdownload"))
                .contains("类型不支持"));
        assertTrue(ChannelInboundDispatcher.attachmentNote(
                AttachmentDownloadResult.saveFailed("a.pdf", "磁盘满")).contains("磁盘满"));
        assertEquals("", ChannelInboundDispatcher.attachmentNote(
                AttachmentDownloadResult.ok(new byte[] {1}, "image/png")), "成功不产提示");
    }

    @Test
    void 附件总数超限截断到八个() {
        List<ChannelAttachment> many = new java.util.ArrayList<>();
        for (int i = 0; i < 12; i++) {
            many.add(new ChannelAttachment("k" + i, "f" + i + ".pdf", "file", i));
        }
        assertEquals(8, ChannelInboundDispatcher.limitAttachments(many).size());
    }

    @Test
    void 附件不超限保持原样() {
        List<ChannelAttachment> two = List.of(
                new ChannelAttachment("k1", "a.pdf", "file", 0),
                new ChannelAttachment("k2", "b.pdf", "file", 1));
        assertEquals(2, ChannelInboundDispatcher.limitAttachments(two).size());
        assertEquals(0, ChannelInboundDispatcher.limitAttachments(null).size(), "null 兜底为空列表");
    }

    @Test
    void 纯附件默认提问图片留空文件请解析() {
        assertEquals("", ChannelInboundDispatcher.defaultAttachmentPrompt("image"), "视觉分支自带默认提问");
        assertEquals("请解析这个文件。", ChannelInboundDispatcher.defaultAttachmentPrompt("file"));
    }

    // ==================== 场景注入（PLAN-FEISHU-UPGRADE §二.5） ====================

    @Test
    void 场景块仅新会话首条注入且自洽() {
        String text = "帮我查下天气";
        String injected = ChannelInboundDispatcher.withScenePreamble(true, text);
        assertTrue(injected.startsWith("[本会话经飞书渠道远控"), injected);
        assertTrue(injected.endsWith(text), "原文在后");
        assertTrue(ChannelInboundDispatcher.SCENE_PREAMBLE.contains("「状态」"), "应提示状态命令");
        assertTrue(ChannelInboundDispatcher.SCENE_PREAMBLE.contains("「停止」"), "应提示停止命令");
        assertTrue(ChannelInboundDispatcher.SCENE_PREAMBLE.contains("「新会话」"), "应提示新建会话命令");
        assertTrue(ChannelInboundDispatcher.SCENE_PREAMBLE.contains("流式卡片"), "应说明流式展示（PLAN-FEISHU-STREAMING-CARD）");
        assertEquals(text, ChannelInboundDispatcher.withScenePreamble(false, text), "既有绑定不注入");
    }

    // ==================== 白名单（评审补充覆盖） ====================

    @Test
    void 白名单空名单全允许() {
        var cfg = new FeishuSettings.Config(true, "app", "secret", Boolean.TRUE, Boolean.FALSE, List.of(), List.of());
        var m = new InboundMessage("feishu", "oc_1", "p2p", "OU_A", "hi", true, 1L, "om_1", null, null);
        assertTrue(ChannelInboundDispatcher.allowed(cfg, m), "空=全允许（2026-12-08 口径）");
    }

    @Test
    void 白名单双命中与拦截() {
        var cfg = new FeishuSettings.Config(true, "app", "secret", Boolean.TRUE, Boolean.FALSE, List.of("OU_A"), List.of("oc_1"));
        assertTrue(ChannelInboundDispatcher.allowed(cfg,
                new InboundMessage("feishu", "oc_1", "p2p", "ou_A", "hi", true, 1L, "om_1", null, null)),
                "大小写不敏感双命中");
        assertFalse(ChannelInboundDispatcher.allowed(cfg,
                new InboundMessage("feishu", "oc_1", "p2p", "ou_x", "hi", true, 1L, "om_2", null, null)),
                "sender 不在名单");
        assertFalse(ChannelInboundDispatcher.allowed(cfg,
                new InboundMessage("feishu", "oc_9", "p2p", "ou_a", "hi", true, 1L, "om_3", null, null)),
                "chat 不在名单");
        var groupOn = new FeishuSettings.Config(true, "app", "secret", Boolean.TRUE, Boolean.TRUE, List.of(), List.of("oc_1"));
        assertFalse(ChannelInboundDispatcher.allowed(groupOn,
                new InboundMessage("feishu", "oc_1", "group", "ou_a", "hi", false, 1L, "om_4", null, null)),
                "群聊未@拒（开关开也不行）");
        assertFalse(ChannelInboundDispatcher.allowed(cfg,
                new InboundMessage("feishu", "oc_1", "p2p", null, "hi", true, 1L, "om_5", null, null)),
                "名单非空时 null sender 不匹配（不 NPE）");
    }

    // ==================== 流式卡片开关（PLAN-FEISHU-STREAMING-CARD 批次 D） ====================

    @Test
    void 流式开关配置与通道类型双判定() {
        var on = new FeishuSettings.Config(true, "app", "secret", Boolean.TRUE, Boolean.FALSE, List.of(), List.of());
        var off = new FeishuSettings.Config(true, "app", "secret", Boolean.FALSE, Boolean.FALSE, List.of(), List.of());
        var legacy = new FeishuSettings.Config(true, "app", "secret", null, Boolean.FALSE, List.of(), List.of());
        assertTrue(ChannelInboundDispatcher.streamingCardEnabled(on, "feishu"), "开启 + 飞书 → 流式");
        assertFalse(ChannelInboundDispatcher.streamingCardEnabled(off, "feishu"), "配置关闭 → 同步路径");
        assertTrue(ChannelInboundDispatcher.streamingCardEnabled(legacy, "feishu"), "旧配置缺字段默认开启");
        assertFalse(ChannelInboundDispatcher.streamingCardEnabled(on, "dingtalk"), "非飞书通道不走卡片");
    }

    // ==================== 补投递群聊过滤（2026-12-10-feishu-group-mention Task 4） ====================

    @Test
    void 补投递仅p2p绑定参与群聊跳过() {
        assertTrue(ChannelInboundDispatcher.catchUpEligible("p2p"), "p2p 绑定照常补投递");
        assertFalse(ChannelInboundDispatcher.catchUpEligible("group"), "群聊绑定跳过补投递");
        assertTrue(ChannelInboundDispatcher.catchUpEligible(null), "旧行无类型视为 p2p 参与补投递（升级回归修复，2026-12-10 评审 P1）");
        assertFalse(ChannelInboundDispatcher.catchUpEligible("external"), "未知类型一律跳过");
    }

    // ==================== 群聊@门（2026-12-10-feishu-group-mention Task 5） ====================

    @Test
    void 群聊mention放行与拦截() {
        var on = new FeishuSettings.Config(true, "app", "secret", Boolean.TRUE, Boolean.TRUE, List.of(), List.of("oc_1"));
        assertTrue(ChannelInboundDispatcher.allowed(on,
                new InboundMessage("feishu", "oc_1", "group", "ou_a", "hi", true, 1L, "om_g1", null, null)),
                "核心放行：开关开+@+chat命中+sender空名单全允许");
        var off = new FeishuSettings.Config(true, "app", "secret", Boolean.TRUE, Boolean.FALSE, List.of(), List.of("oc_1"));
        var legacy = new FeishuSettings.Config(true, "app", "secret", Boolean.TRUE, null, List.of(), List.of("oc_1"));
        assertFalse(ChannelInboundDispatcher.allowed(off,
                new InboundMessage("feishu", "oc_1", "group", "ou_a", "hi", true, 1L, "om_g2", null, null)),
                "开关 false 拒");
        assertFalse(ChannelInboundDispatcher.allowed(legacy,
                new InboundMessage("feishu", "oc_1", "group", "ou_a", "hi", true, 1L, "om_g3", null, null)),
                "旧配置缺字段（null）默认关");
        var noChats = new FeishuSettings.Config(true, "app", "secret", Boolean.TRUE, Boolean.TRUE, List.of(), List.of());
        assertTrue(ChannelInboundDispatcher.allowed(noChats,
                new InboundMessage("feishu", "oc_9", "group", "ou_a", "hi", true, 1L, "om_g4", null, null)),
                "群聊 chat 空白名单放行（@我仍是门槛，2026-12-10 开放语义）");
        var senderList = new FeishuSettings.Config(true, "app", "secret", Boolean.TRUE, Boolean.TRUE,
                List.of("ou_boss"), List.of("oc_1"));
        assertFalse(ChannelInboundDispatcher.allowed(senderList,
                new InboundMessage("feishu", "oc_1", "group", "ou_a", "hi", true, 1L, "om_g5", null, null)),
                "sender 名单非空不匹配拒");
        assertTrue(ChannelInboundDispatcher.allowed(senderList,
                new InboundMessage("feishu", "oc_1", "group", "ou_boss", "hi", true, 1L, "om_g6", null, null)),
                "sender×chat 双命中放行");
        assertFalse(ChannelInboundDispatcher.allowed(on,
                new InboundMessage("feishu", "oc_1", "external", "ou_a", "hi", true, 1L, "om_g7", null, null)),
                "非法 chatType 拒");
    }

    // ==================== 补投递附件分轨（2026-12-13-PLAN-FEISHU-CATCHUP-ATTACHMENTS） ====================

    @Test
    void 补投递附件消息判定有附件即入列() {
        var file = new FeishuChannel.HistoryMessage("om_f1", 1L, "ou_a", "",
                "file", "{\"file_key\":\"file_v3_x\",\"file_name\":\"月度汇报.pptx\"}");
        var text = new FeishuChannel.HistoryMessage("om_t1", 2L, "ou_a", "纯文本", null, null);
        var empty = new FeishuChannel.HistoryMessage("om_e1", 3L, "ou_a", "", null, null);
        assertTrue(ChannelInboundDispatcher.catchUpHasContent(file), "file 消息 text 空但附件在列");
        assertTrue(ChannelInboundDispatcher.catchUpHasContent(text));
        assertFalse(ChannelInboundDispatcher.catchUpHasContent(empty), "无文本无附件不触发");
    }

    @Test
    void 补投递附件提取与类型解析() {
        var file = new FeishuChannel.HistoryMessage("om_f2", 1L, "ou_a", "",
                "file", "{\"file_key\":\"file_v3_x\",\"file_name\":\"季度报告.pdf\"}");
        List<ChannelAttachment> atts = ChannelInboundDispatcher.attachmentsOf(file);
        assertEquals(1, atts.size());
        assertEquals("file_v3_x", atts.get(0).resourceKey());
        assertEquals("季度报告.pdf", atts.get(0).fileName());
        assertEquals("file", atts.get(0).msgType());
        // 旧数据/无附件：msgType 或 content 缺失返回空列表，不抛异常
        assertTrue(ChannelInboundDispatcher.attachmentsOf(
                new FeishuChannel.HistoryMessage("om_o1", 1L, "ou_a", "旧格式", null, null)).isEmpty(),
                "旧格式无 msgType 不会白解析");
        assertTrue(ChannelInboundDispatcher.attachmentsOf(
                new FeishuChannel.HistoryMessage("om_o2", 1L, "ou_a", "", "file", null)).isEmpty(),
                "content 缺失安全返回空");
    }

    @Test
    void 补投递图片消息同样独立分轨() {
        var image = new FeishuChannel.HistoryMessage("om_i1", 1L, "ou_a", "",
                "image", "{\"image_key\":\"img_v1_abc\"}");
        List<ChannelAttachment> atts = ChannelInboundDispatcher.attachmentsOf(image);
        assertEquals(1, atts.size());
        assertEquals("image", atts.get(0).msgType());
        assertTrue(ChannelInboundDispatcher.catchUpHasContent(image), "图片消息入列，重启后不再丢图");
    }
}
