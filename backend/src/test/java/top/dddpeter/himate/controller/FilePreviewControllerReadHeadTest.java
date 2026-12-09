package top.dddpeter.himate.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 文本预览服务端截断单测（2026-12-09 KNOWN-ISSUE 预览卡顿）：readHead 只读头部 limit
 * 字节、UTF-8 字符边界回退——多字节字符被切半时尾部不得出现 � 替换符。
 */
class FilePreviewControllerReadHeadTest {

    @TempDir
    Path dir;

    @Test
    void 小于上限_全文返回() throws Exception {
        Path f = dir.resolve("a.txt");
        Files.writeString(f, "你好，世界 hello", StandardCharsets.UTF_8);
        byte[] head = FilePreviewController.readHead(f, 1024);
        assertEquals("你好，世界 hello", new String(head, StandardCharsets.UTF_8));
    }

    @Test
    void 超上限_只读头部且不切坏多字节字符() throws Exception {
        // ASCII 填充到接近边界，末尾放 3 字节中文字符——切点大概率落在多字节序列中间
        String ascii = "a".repeat(100);
        String tail = "中文测试defg中文测试";
        Path f = dir.resolve("big.txt");
        Files.writeString(f, ascii + tail, StandardCharsets.UTF_8);
        int limit = 100 + 4; // 故意切在第 2 个中文字符（3 字节序列）中间附近
        byte[] head = FilePreviewController.readHead(f, limit);
        assertTrue(head.length <= limit);
        String text = new String(head, StandardCharsets.UTF_8);
        // 无替换符：任何被切半的序列都已在字节层回退掉
        assertFalse(text.contains("�"), "截断点不得产生 U+FFFD");
        assertTrue(text.startsWith("a".repeat(100)));
        // 末尾字符要么完整要么整体缺失（不存在残缺字节）
        String decoded = text.substring(100);
        assertTrue(decoded.chars().noneMatch(c -> c == 0xFFFD));
    }

    @Test
    void 空文件_返回空数组() throws Exception {
        Path f = dir.resolve("empty.txt");
        Files.writeString(f, "");
        assertEquals(0, FilePreviewController.readHead(f, 100).length);
    }
}
