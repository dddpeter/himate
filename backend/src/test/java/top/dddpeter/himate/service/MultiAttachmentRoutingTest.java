package top.dddpeter.himate.service;

import org.junit.jupiter.api.Test;
import top.dddpeter.himate.model.ChatRequest;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 多附件请求分流：isImageRequest / imagePathList / docAttachments 的 attachments 与旧单字段兼容口径。
 */
class MultiAttachmentRoutingTest {

    private static ChatRequest.Attachment att(String path, String type) {
        ChatRequest.Attachment a = new ChatRequest.Attachment();
        a.setName(path);
        a.setPath(path);
        a.setType(type);
        return a;
    }

    @Test
    void attachments多图命中图片请求() {
        ChatRequest req = new ChatRequest();
        req.setAttachments(List.of(att("a.png", "image"), att("b.jpg", "image")));
        assertTrue(HiMateService.isImageRequest(req));
        assertEquals(List.of("a.png", "b.jpg"), HiMateService.imagePathList(req));
    }

    @Test
    void 图文混发取全部图片() {
        ChatRequest req = new ChatRequest();
        req.setAttachments(List.of(att("a.png", "image"), att("doc.pdf", "pdf"), att("b.png", "image")));
        assertTrue(HiMateService.isImageRequest(req));
        assertEquals(List.of("a.png", "b.png"), HiMateService.imagePathList(req));
        assertEquals(1, HiMateService.docAttachments(req).size(), "文档附件只留非 image 项");
    }

    @Test
    void 纯文档不进图片链路() {
        ChatRequest req = new ChatRequest();
        req.setAttachments(List.of(att("a.pdf", "pdf"), att("b.docx", "word")));
        assertFalse(HiMateService.isImageRequest(req));
    }

    @Test
    void 旧单附件字段仍走图片链路() {
        ChatRequest req = new ChatRequest();
        req.setFilePath("shot.png");
        req.setFileType("image");
        assertTrue(HiMateService.isImageRequest(req), "无 attachments 时旧字段兜底");
        assertEquals(List.of("shot.png"), HiMateService.imagePathList(req));
    }

    @Test
    void 旧单文档字段归入文档附件() {
        ChatRequest req = new ChatRequest();
        req.setFilePath("doc.pdf");
        req.setFileType("pdf");
        assertFalse(HiMateService.isImageRequest(req));
        assertEquals(1, HiMateService.docAttachments(req).size());
        assertEquals("doc.pdf", HiMateService.docAttachments(req).get(0).getPath());
    }

    @Test
    void 无附件不误判() {
        assertFalse(HiMateService.isImageRequest(new ChatRequest()));
        assertTrue(HiMateService.docAttachments(new ChatRequest()).isEmpty());
    }

    @Test
    void attachments优先于旧字段() {
        ChatRequest req = new ChatRequest();
        req.setAttachments(List.of(att("new.png", "image")));
        req.setFilePath("old.png");
        req.setFileType("image");
        assertEquals(List.of("new.png"), HiMateService.imagePathList(req), "attachments 非空时旧字段不再叠加");
    }

    @Test
    void 图片超服务端上限截断() {
        ChatRequest req = new ChatRequest();
        req.setAttachments(List.of(
                att("1.png", "image"), att("2.png", "image"), att("3.png", "image"), att("4.png", "image"),
                att("5.png", "image"), att("6.png", "image"), att("7.png", "image")));
        java.util.List<String> paths = HiMateService.imagePathList(req);
        assertEquals(4, paths.size(), "超限截断保留前 4 张");
        assertEquals("1.png", paths.get(0), "截断保留最早的图片");
    }
}
