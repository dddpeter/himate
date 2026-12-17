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

    /** 2026-12-17 补：常见文本后缀曾一律落 binary（「暂不支持预览」）。 */
    @Test
    void commonTextExtensionsAreText() {
        assertEquals("text", FilePreviewController.kindOf("style.scss"));
        assertEquals("text", FilePreviewController.kindOf("App.vue"));
        assertEquals("text", FilePreviewController.kindOf("main.dart"));
        assertEquals("text", FilePreviewController.kindOf("init.lua"));
        assertEquals("text", FilePreviewController.kindOf("app.tf"));
        assertEquals("text", FilePreviewController.kindOf("api.proto"));
        assertEquals("text", FilePreviewController.kindOf("Dockerfile.dev"));
        assertEquals("text", FilePreviewController.kindOf("main.hcl"));
        assertEquals("text", FilePreviewController.kindOf("subtitle.srt"));
        assertEquals("text", FilePreviewController.kindOf("weblink.env"));
    }

    /** 裸文件名（无扩展名约定文件）与点前缀配置文件走 text。 */
    @Test
    void bareAndDotPrefixedFilenamesAreText() {
        assertEquals("text", FilePreviewController.kindOf("Makefile"));
        assertEquals("text", FilePreviewController.kindOf("Dockerfile"));
        assertEquals("text", FilePreviewController.kindOf("Jenkinsfile"));
        assertEquals("text", FilePreviewController.kindOf(".env"));
        assertEquals("text", FilePreviewController.kindOf(".gitignore"));
        assertEquals("text", FilePreviewController.kindOf(".npmrc"));
        assertEquals("text", FilePreviewController.kindOf("src\\app\\.browserslistrc"));
        // 反例：无扩展名且非约定名仍 binary；带第二个点的点文件（.env.local）走 env 分支外的 default→binary
        assertEquals("binary", FilePreviewController.kindOf("随便起的名字"));
        assertEquals("binary", FilePreviewController.kindOf("data.bin"));
    }
}
