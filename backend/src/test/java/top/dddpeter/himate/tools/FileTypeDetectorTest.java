package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FileTypeDetector 单测：上传类型判定（文档 / 图片 / 未知）与图片 MIME。
 */
class FileTypeDetectorTest {

    @Test
    void 文档类型保持既有语义() {
        assertEquals("pdf", FileTypeDetector.guess("报告.PDF"));
        assertEquals("word", FileTypeDetector.guess("说明.docx"));
        assertEquals("ppt", FileTypeDetector.guess("方案.pptx"));
        assertEquals("txt", FileTypeDetector.guess("note.txt"));
        assertEquals(FileTypeDetector.TYPE_DOCUMENT, "document", "常量用于外部判断");
    }

    @Test
    void 图片扩展名识别为image() {
        assertEquals(FileTypeDetector.TYPE_IMAGE, FileTypeDetector.guess("a.png"));
        assertEquals(FileTypeDetector.TYPE_IMAGE, FileTypeDetector.guess("b.JPG"));
        assertEquals(FileTypeDetector.TYPE_IMAGE, FileTypeDetector.guess("c.jpeg"));
        assertEquals(FileTypeDetector.TYPE_IMAGE, FileTypeDetector.guess("d.webp"));
        assertEquals(FileTypeDetector.TYPE_IMAGE, FileTypeDetector.guess("e.GIF"));
    }

    @Test
    void 未知与空值返回unknown() {
        assertEquals(FileTypeDetector.TYPE_UNKNOWN, FileTypeDetector.guess("app.exe"));
        assertEquals(FileTypeDetector.TYPE_UNKNOWN, FileTypeDetector.guess("x.zip"));
        assertEquals(FileTypeDetector.TYPE_UNKNOWN, FileTypeDetector.guess(""));
        assertEquals(FileTypeDetector.TYPE_UNKNOWN, FileTypeDetector.guess(null));
    }

    @Test
    void 图片MIME按扩展名推断() {
        assertEquals("image/jpeg", FileTypeDetector.imageMimeType("a.jpg"));
        assertEquals("image/jpeg", FileTypeDetector.imageMimeType("a.JPEG"));
        assertEquals("image/webp", FileTypeDetector.imageMimeType("a.webp"));
        assertEquals("image/gif", FileTypeDetector.imageMimeType("a.gif"));
        assertEquals("image/png", FileTypeDetector.imageMimeType("a.png"));
        assertEquals("image/png", FileTypeDetector.imageMimeType(null), "未知回退 png");
    }

    @Test
    void isImageFile不误判文档() {
        assertTrue(FileTypeDetector.isImageFile("photo.png"));
        assertFalse(FileTypeDetector.isImageFile("report.pdf"));
        assertFalse(FileTypeDetector.isImageFile("x.docx"));
        assertFalse(FileTypeDetector.isImageFile(null));
    }
}