package top.dddpeter.himate.controller;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 预览路径归一单测（2026-12-09 用户报障：agent 写的 ~/ai_files/... 被当存储相对路径，
 * 拼成 /data/files/~/... 必 404）：~ 语义与 FileTools.expand 一致（home 为基），
 * 绝对路径原样，存储相对路径拼根目录（分隔符跟随 root 风格）。
 */
class FilePreviewControllerAbsoluteOfTest {

    private static String originalHome;

    @BeforeAll
    static void 固定home() {
        originalHome = System.getProperty("user.home");
        System.setProperty("user.home", "/home/peter");
    }

    @AfterAll
    static void 还原home() {
        System.setProperty("user.home", originalHome);
    }

    @Test
    void 波浪号裸记法_展开为home() {
        assertEquals("/home/peter", FilePreviewController.absoluteOf("~", "/data/files"));
    }

    @Test
    void 波浪号斜杠记法_展开为home下路径() {
        assertEquals("/home/peter/ai_files/agent-trends-2026/ppt/index.html",
                FilePreviewController.absoluteOf("~/ai_files/agent-trends-2026/ppt/index.html", "/data/files"));
    }

    @Test
    void 波浪号反斜杠记法_同样展开() {
        assertEquals("/home/peter\\ai_files\\x.md",
                FilePreviewController.absoluteOf("~\\ai_files\\x.md", "/data/files"));
    }

    @Test
    void 绝对路径_原样返回() {
        assertEquals("/works/workspace/x/index.html",
                FilePreviewController.absoluteOf("/works/workspace/x/index.html", "/data/files"));
    }

    @Test
    void 存储相对路径_拼到根目录() {
        assertEquals("/data/files/abc.docx", FilePreviewController.absoluteOf("abc.docx", "/data/files"));
    }

    @Test
    void 存储相对路径_带斜杠前缀剥掉再拼() {
        assertEquals("/data/files/abc.docx", FilePreviewController.absoluteOf("/files/abc.docx", "/data/files"));
    }

    @Test
    void 存储相对路径_windows风格root跟随反斜杠() {
        assertEquals("C:\\store\\abc.docx", FilePreviewController.absoluteOf("abc.docx", "C:\\store"));
    }

    @Test
    void null与空白_落到存储根() {
        // joinStorageRelative 对空 rel 补分隔符：/data/files + "/" —— 尾随斜杠解析等价存储根
        assertEquals("/data/files/", FilePreviewController.absoluteOf(null, "/data/files"));
        assertEquals("/data/files/", FilePreviewController.absoluteOf("  ", "/data/files"));
    }
}
