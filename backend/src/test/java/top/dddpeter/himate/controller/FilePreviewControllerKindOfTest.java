package top.dddpeter.himate.controller;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** kindOf 扩展分支（DESIGN §3）：pdf/xlsx/xls/ppt/pptx/doc 六类映射。 */
class FilePreviewControllerKindOfTest {

    @Test
    void officeKinds() {
        assertEquals("pdf", FilePreviewController.kindOf("a.pdf"));
        assertEquals("xlsx", FilePreviewController.kindOf("报表.xlsx"));
        assertEquals("xlsx", FilePreviewController.kindOf("old.xls"));
        assertEquals("ppt", FilePreviewController.kindOf("deck.pptx"));
        assertEquals("ppt", FilePreviewController.kindOf("deck.PPT"));
        assertEquals("doc", FilePreviewController.kindOf("a.doc"));
        assertEquals("docx", FilePreviewController.kindOf("a.docx"));
    }

    @Test
    void existingKindsUnchanged() {
        assertEquals("markdown", FilePreviewController.kindOf("a.md"));
        assertEquals("image", FilePreviewController.kindOf("a.png"));
        assertEquals("text", FilePreviewController.kindOf("a.java"));
        assertEquals("binary", FilePreviewController.kindOf("a.zst"));
        assertEquals("binary", FilePreviewController.kindOf("noext"));
    }
}
