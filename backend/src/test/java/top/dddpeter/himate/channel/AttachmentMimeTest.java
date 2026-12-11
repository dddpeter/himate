package top.dddpeter.himate.channel;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AttachmentMime} 单测（DESIGN-FEISHU-ATTACHMENTS §3.4 / D4）：
 * magic bytes 嗅探 + 文件名扩展名兜底 + 可执行扩展名黑名单。
 */
class AttachmentMimeTest {

    @Test
    void 嗅探png() {
        byte[] data = new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
        assertEquals("image/png", AttachmentMime.sniff(data));
    }

    @Test
    void 嗅探jpeg() {
        byte[] data = new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
        assertEquals("image/jpeg", AttachmentMime.sniff(data));
    }

    @Test
    void 嗅探pdf() {
        byte[] data = "%PDF-1.7".getBytes(StandardCharsets.US_ASCII);
        assertEquals("application/pdf", AttachmentMime.sniff(data));
    }

    @Test
    void 嗅探zip() {
        byte[] data = new byte[] {'P', 'K', 0x03, 0x04};
        assertEquals("application/zip", AttachmentMime.sniff(data));
    }

    @Test
    void 无法嗅探返回空() {
        assertEquals("", AttachmentMime.sniff(new byte[] {1, 2, 3}));
    }

    @Test
    void 空字节返回空() {
        assertEquals("", AttachmentMime.sniff(new byte[0]));
    }

    @Test
    void 按文件名得扩展名() {
        assertEquals("pdf", AttachmentMime.extensionFor("报告.PDF", "application/pdf"));
    }

    @Test
    void 嗅探优先于文件名扩展名() {
        // 名为 .jpg 实为 PDF 字节：按嗅探给 .pdf
        assertEquals("pdf", AttachmentMime.resolveExtension("photo.jpg", "%PDF-1.7".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void 无扩展名按嗅探补全() {
        assertEquals("pdf", AttachmentMime.resolveExtension("无扩展名文件", "%PDF-1.7".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void 都判不出回退bin() {
        assertEquals("bin", AttachmentMime.resolveExtension("未知文件", new byte[] {1, 2, 3}));
    }

    @Test
    void 可执行文件扩展名被拒绝() {
        assertTrue(AttachmentMime.isBlockedExtension("exe"));
        assertTrue(AttachmentMime.isBlockedExtension("ps1"));
        assertFalse(AttachmentMime.isBlockedExtension("pdf"));
    }

    // ==================== 补充覆盖 ====================

    @Test
    void 嗅探gif() {
        assertEquals("image/gif", AttachmentMime.sniff("GIF89a......".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void 嗅探webp() {
        byte[] data = new byte[16];
        byte[] riff = "RIFF".getBytes(StandardCharsets.US_ASCII);
        byte[] webp = "WEBP".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(riff, 0, data, 0, 4);
        System.arraycopy(webp, 0, data, 8, 4);
        assertEquals("image/webp", AttachmentMime.sniff(data));
    }

    @Test
    void 嗅探bmp() {
        assertEquals("image/bmp", AttachmentMime.sniff("BM......".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void 嗅探mp4() {
        byte[] data = new byte[12];
        System.arraycopy(new byte[] {0, 0, 0, 0x18}, 0, data, 0, 4);
        System.arraycopy("ftyp".getBytes(StandardCharsets.US_ASCII), 0, data, 4, 4);
        assertEquals("video/mp4", AttachmentMime.sniff(data));
    }

    @Test
    void 嗅探ogg() {
        assertEquals("audio/ogg", AttachmentMime.sniff("OggS......".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void 嗅探mp3() {
        assertEquals("audio/mpeg", AttachmentMime.sniff("ID3......".getBytes(StandardCharsets.US_ASCII)));
    }

    @Test
    void 嗅探docx() {
        byte[] data = ("PK" + "word/document.xml").getBytes(StandardCharsets.UTF_8);
        assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                AttachmentMime.sniff(data));
    }

    @Test
    void 扩展名大写归一() {
        assertEquals("png", AttachmentMime.extensionFor("A.PNG", ""));
    }

    @Test
    void 文件名无扩展名时按mime映射() {
        assertEquals("png", AttachmentMime.extensionFor("无扩展名", "image/png"));
    }

    @Test
    void 非法扩展名不认() {
        assertEquals("", AttachmentMime.extensionFor("x.verylongextensionname", ""));
    }

    @Test
    void 黑名单扩展名在解析时被拒() {
        assertEquals("bin", AttachmentMime.resolveExtension("evil.exe", new byte[] {1, 2, 3}));
    }

    @Test
    void 黑名单扩展名大小写不敏感() {
        assertTrue(AttachmentMime.isBlockedExtension("EXE"));
        assertTrue(AttachmentMime.isBlockedExtension(".jar"));
        assertFalse(AttachmentMime.isBlockedExtension("docx"));
    }
}
