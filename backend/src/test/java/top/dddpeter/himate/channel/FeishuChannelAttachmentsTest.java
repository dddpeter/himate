package top.dddpeter.himate.channel;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 飞书入站多附件解析单测（DESIGN-FEISHU-ATTACHMENTS §3.1）：
 * 一条消息可带多个附件，post 富文本里的内嵌图也要被收上来。
 */
class FeishuChannelAttachmentsTest {

    // ==================== 单附件类消息（image / file / media / audio） ====================

    @Test
    void 图片消息解析出单个附件() {
        List<ChannelAttachment> list = FeishuChannel.extractAttachments(
                "image", "{\"image_key\":\"img_v1_abc\"}", 0);
        assertEquals(1, list.size());
        assertEquals("img_v1_abc", list.get(0).resourceKey());
        assertEquals("image", list.get(0).msgType());
        assertNull(list.get(0).fileName(), "图片消息没有原始文件名");
    }

    @Test
    void 文件消息解析出文件名() {
        List<ChannelAttachment> list = FeishuChannel.extractAttachments(
                "file", "{\"file_key\":\"file_v1_x\",\"file_name\":\"季度报告.pdf\"}", 0);
        assertEquals(1, list.size());
        assertEquals("file_v1_x", list.get(0).resourceKey());
        assertEquals("季度报告.pdf", list.get(0).fileName());
        assertEquals("file", list.get(0).msgType());
    }

    @Test
    void 媒体与语音消息按各自类型解析() {
        List<ChannelAttachment> media = FeishuChannel.extractAttachments(
                "media", "{\"file_key\":\"media_v1_m\",\"file_name\":\"演示.mp4\"}", 0);
        assertEquals(1, media.size());
        assertEquals("media", media.get(0).msgType());
        assertEquals("演示.mp4", media.get(0).fileName());

        List<ChannelAttachment> audio = FeishuChannel.extractAttachments(
                "audio", "{\"file_key\":\"audio_v1_a\",\"file_name\":\"语音.mp3\"}", 0);
        assertEquals(1, audio.size());
        assertEquals("audio", audio.get(0).msgType());
        assertEquals("语音.mp3", audio.get(0).fileName());
    }

    @Test
    void 文件名为空串时置空() {
        List<ChannelAttachment> list = FeishuChannel.extractAttachments(
                "file", "{\"file_key\":\"file_v1_x\",\"file_name\":\"\"}", 0);
        assertEquals(1, list.size());
        assertNull(list.get(0).fileName());
    }

    // ==================== post 富文本内嵌图片 ====================

    @Test
    void post富文本解析出内嵌图片() {
        String content = "{\"post\":{\"zh-cn\":{\"content\":[["
                + "{\"tag\":\"img\",\"image_key\":\"img_post_1\"},"
                + "{\"tag\":\"text\",\"text\":\"说明\"}]]}}}";
        List<ChannelAttachment> list = FeishuChannel.extractAttachments("post", content, 0);
        assertEquals(1, list.size());
        assertEquals("img_post_1", list.get(0).resourceKey());
        assertNull(list.get(0).fileName());
        assertEquals("image", list.get(0).msgType(), "post 内嵌图按图片分流（不记 post-image）");
    }

    @Test
    void post富文本多张图片按顺序编号() {
        String content = "{\"post\":{\"zh-cn\":{\"content\":[["
                + "{\"tag\":\"img\",\"image_key\":\"img_a\"},"
                + "{\"tag\":\"img\",\"image_key\":\"img_b\"}]]}}}";
        List<ChannelAttachment> list = FeishuChannel.extractAttachments("post", content, 0);
        assertEquals(2, list.size());
        assertEquals(0, list.get(0).index());
        assertEquals(1, list.get(1).index());
        assertEquals("img_a", list.get(0).resourceKey());
        assertEquals("img_b", list.get(1).resourceKey());
    }

    @Test
    void post富文本跨段落与多语言都能收图() {
        String content = "{\"post\":{\"zh-cn\":{\"content\":[["
                + "{\"tag\":\"text\",\"text\":\"第一段\"}],["
                + "{\"tag\":\"img\",\"image_key\":\"img_c\"}]]},"
                + "\"en_us\":{\"content\":[["
                + "{\"tag\":\"img\",\"image_key\":\"img_d\"}]]}}}";
        List<ChannelAttachment> list = FeishuChannel.extractAttachments("post", content, 0);
        assertEquals(2, list.size());
        assertEquals("img_c", list.get(0).resourceKey());
        assertEquals("img_d", list.get(1).resourceKey());
    }

    @Test
    void post序号从基准偏移() {
        String content = "{\"post\":{\"zh-cn\":{\"content\":[["
                + "{\"tag\":\"img\",\"image_key\":\"img_x\"},"
                + "{\"tag\":\"img\",\"image_key\":\"img_y\"}]]}}}";
        List<ChannelAttachment> list = FeishuChannel.extractAttachments("post", content, 3);
        assertEquals(2, list.size());
        assertEquals(3, list.get(0).index());
        assertEquals(4, list.get(1).index());
    }

    // ==================== 兜底：非附件 / 缺 key / 结构损坏 ====================

    @Test
    void 非附件消息返回空列表() {
        assertTrue(FeishuChannel.extractAttachments("text", "{\"text\":\"hi\"}", 0).isEmpty());
    }

    @Test
    void 附件key缺失返回空列表() {
        assertTrue(FeishuChannel.extractAttachments("image", "{}", 0).isEmpty());
    }

    @Test
    void post结构损坏返回空列表不抛异常() {
        assertTrue(FeishuChannel.extractAttachments("post", "{broken", 0).isEmpty());
    }

    @Test
    void 空内容与空类型返回空列表() {
        assertTrue(FeishuChannel.extractAttachments("image", null, 0).isEmpty());
        assertTrue(FeishuChannel.extractAttachments(null, "{\"image_key\":\"k\"}", 0).isEmpty());
    }
}
