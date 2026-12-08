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
    void 非命令返回null() {
        assertNull(ChannelInboundDispatcher.parseCommand(null));
        assertNull(ChannelInboundDispatcher.parseCommand(""));
        assertNull(ChannelInboundDispatcher.parseCommand("   "));
        assertNull(ChannelInboundDispatcher.parseCommand("停止一下这个任务"));
        assertNull(ChannelInboundDispatcher.parseCommand("stop the server"));
        assertNull(ChannelInboundDispatcher.parseCommand("帮我看看状态页"));
        assertNull(ChannelInboundDispatcher.parseCommand("/stop extra"));
    }

    @Test
    void 补投递单条直发不加头部() {
        String batch = ChannelInboundDispatcher.buildCatchUpBatch(List.of(
                new FeishuChannel.HistoryMessage("om_2", 2L, "ou_a", "帮我查下天气")));
        assertEquals("帮我查下天气", batch);
    }

    @Test
    void 补投递多条加头部与列表() {
        String batch = ChannelInboundDispatcher.buildCatchUpBatch(List.of(
                new FeishuChannel.HistoryMessage("om_1", 1L, "ou_a", "第一条"),
                new FeishuChannel.HistoryMessage("om_2", 2L, "ou_a", "第二条")));
        assertTrue(batch.startsWith("[飞书补投递：距上次处理新增 2 条]"), batch);
        assertTrue(batch.contains("\n- 第一条"));
        assertTrue(batch.contains("\n- 第二条"));
    }

    @Test
    void 补投递超上限保留最新并注明省略() {
        List<FeishuChannel.HistoryMessage> missed = new java.util.ArrayList<>();
        for (int i = 1; i <= 60; i++) {
            missed.add(new FeishuChannel.HistoryMessage("om_" + i, i, "ou_a", "消息" + i));
        }
        String batch = ChannelInboundDispatcher.buildCatchUpBatch(missed);
        assertTrue(batch.contains("新增 60 条"), batch);
        assertTrue(batch.contains("最早 10 条已省略，以下为最新 50 条"), batch);
        assertFalse(batch.contains("消息10\n") && batch.contains("- 消息1\n"), "最旧的应被省略");
        assertTrue(batch.contains("- 消息60"), "最新的保留");
    }

    // ==================== 附件（PLAN-FEISHU-UPGRADE §二.7） ====================

    @Test
    void 附件fileType图片进视觉分支() {
        assertEquals("image", ChannelInboundDispatcher.attachmentFileType("image", null));
        assertEquals("image", ChannelInboundDispatcher.attachmentFileType("image", "奇怪名字.jpg"));
        assertEquals("pdf", ChannelInboundDispatcher.attachmentFileType("file", "报告.PDF "));
        assertEquals("docx", ChannelInboundDispatcher.attachmentFileType("media", "a.b.docx"));
        assertEquals("bin", ChannelInboundDispatcher.attachmentFileType("file", "无扩展名"));
        assertEquals("bin", ChannelInboundDispatcher.attachmentFileType("file", null));
        assertEquals("php", ChannelInboundDispatcher.attachmentFileType("file", "注入.exe..php"), "末段口径同 FileStorageService");
    }

    @Test
    void 附件落盘扩展名防注入与图片默认png() {
        assertEquals("pdf", ChannelInboundDispatcher.attachmentExtension("报告.PDF ", "file"));
        assertEquals("png", ChannelInboundDispatcher.attachmentExtension(null, "image"));
        assertEquals("bin", ChannelInboundDispatcher.attachmentExtension(null, "file"));
        assertEquals("bin", ChannelInboundDispatcher.attachmentExtension("evil.exe;drop", "file"), "末段含非法字符整体丢弃");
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
        assertEquals(text, ChannelInboundDispatcher.withScenePreamble(false, text), "既有绑定不注入");
    }
}
