package top.dddpeter.himate.channel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 附件下载结果分级单测（DESIGN-FEISHU-ATTACHMENTS §3.2 D8）：
 * 「超限 / 下载失败 / 类型不支持」要给用户不同的提示语，原因不能混为一谈。
 */
class AttachmentDownloadResultTest {

    @Test
    void 成功结果携带字节与类型() {
        AttachmentDownloadResult r = AttachmentDownloadResult.ok(new byte[] {1, 2}, "image/png");
        assertTrue(r.ok());
        assertEquals(2, r.data().length);
        assertEquals("image/png", r.mimeType());
        assertEquals(AttachmentDownloadResult.Reason.OK, r.reason());
    }

    @Test
    void 超限结果带文件名() {
        AttachmentDownloadResult r = AttachmentDownloadResult.tooLarge("大文件.zip");
        assertFalse(r.ok());
        assertEquals(AttachmentDownloadResult.Reason.TOO_LARGE, r.reason());
        assertEquals("大文件.zip", r.fileName());
    }

    @Test
    void 失败结果原因为下载失败() {
        AttachmentDownloadResult r = AttachmentDownloadResult.failed("权限不足");
        assertFalse(r.ok());
        assertEquals(AttachmentDownloadResult.Reason.DOWNLOAD_FAILED, r.reason());
        assertEquals("权限不足", r.detail());
    }

    @Test
    void 超限与失败原因不同() {
        assertNotEquals(AttachmentDownloadResult.tooLarge("a.zip").reason(),
                AttachmentDownloadResult.failed("x").reason());
    }

    @Test
    void 类型不支持与落盘失败各自带原因() {
        AttachmentDownloadResult unsupported = AttachmentDownloadResult.unsupportedType("a.exe", "application/x-msdownload");
        assertFalse(unsupported.ok());
        assertEquals(AttachmentDownloadResult.Reason.UNSUPPORTED_TYPE, unsupported.reason());
        assertEquals("a.exe", unsupported.fileName());
        assertEquals("application/x-msdownload", unsupported.mimeType());

        AttachmentDownloadResult saveFailed = AttachmentDownloadResult.saveFailed("b.pdf", "磁盘只读");
        assertFalse(saveFailed.ok());
        assertEquals(AttachmentDownloadResult.Reason.SAVE_FAILED, saveFailed.reason());
        assertEquals("b.pdf", saveFailed.fileName());
        assertEquals("磁盘只读", saveFailed.detail());
    }
}
