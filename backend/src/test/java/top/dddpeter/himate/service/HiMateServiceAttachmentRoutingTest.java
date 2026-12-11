package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;

import top.dddpeter.himate.model.ChatRequest;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 附件请求的文档判定（2026-12-11 飞书多附件）：
 * 文档问答的意图门槛与解析都必须认「附件列表」——只认旧 filePath 会让
 * 「一次发多份文档」丢掉除第一份外的全部文档（同步与流式链路都受影响）。
 */
class HiMateServiceAttachmentRoutingTest {

    private static ChatRequest.Attachment att(String name, String path, String type) {
        ChatRequest.Attachment a = new ChatRequest.Attachment();
        a.setName(name);
        a.setPath(path);
        a.setType(type);
        return a;
    }

    @Test
    void 附件列表含文档判定为带文档() {
        ChatRequest req = new ChatRequest();
        req.setAttachments(List.of(att("季度报告.pdf", "1_季度报告.pdf", "pdf")));
        assertTrue(HiMateService.hasDocumentAttachment(req));
    }

    @Test
    void 只有图片附件不算文档() {
        ChatRequest req = new ChatRequest();
        req.setAttachments(List.of(att("图.png", "1_图.png", "image")));
        assertFalse(HiMateService.hasDocumentAttachment(req), "图片走视觉分支，不该进文档问答");
    }

    @Test
    void 旧单字段filePath仍算文档() {
        ChatRequest req = new ChatRequest();
        req.setFilePath("legacy.pdf");
        req.setFileType("pdf");
        assertTrue(HiMateService.hasDocumentAttachment(req), "旧单附件口径不能破（桌面端历史请求）");
    }

    @Test
    void 空请求不带文档() {
        assertFalse(HiMateService.hasDocumentAttachment(new ChatRequest()));
    }

    @Test
    void 多文档按列表全部取出且顺序不乱() {
        ChatRequest req = new ChatRequest();
        req.setAttachments(List.of(
                att("a.pdf", "1_a.pdf", "pdf"),
                att("b.docx", "2_b.docx", "docx"),
                att("c.png", "3_c.png", "image")));
        List<ChatRequest.Attachment> docs = HiMateService.docAttachments(req);
        assertEquals(2, docs.size(), "图片不进文档列表");
        assertEquals("a.pdf", docs.get(0).getName());
        assertEquals("b.docx", docs.get(1).getName());
    }

    @Test
    void 图片列表与文档列表互补且图片取全部() {
        ChatRequest req = new ChatRequest();
        req.setAttachments(List.of(
                att("a.pdf", "1_a.pdf", "pdf"),
                att("b.png", "2_b.png", "image"),
                att("c.jpg", "3_c.jpg", "image")));
        assertEquals(2, HiMateService.imagePathList(req).size(), "两张图都进多模态");
        assertEquals(1, HiMateService.docAttachments(req).size());
    }
}
