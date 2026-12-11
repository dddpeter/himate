package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 命令输出编码自动检测单测（吸收自 agentscope coding/ShellCommandTool 的 charset 能力）。
 * 场景：中文 Windows 的 cmd/PowerShell 输出为 ANSI(GBK)，硬编码 UTF-8 解码会乱码。
 */
class ShellEncodingTest {

    private static final Charset GBK = Charset.forName("GBK");

    @Test
    void utf8中文识别为utf8() {
        byte[] bytes = "评估吸收可行性：中文输出".getBytes(StandardCharsets.UTF_8);
        assertEquals(StandardCharsets.UTF_8, ShellTools.detectCharset(bytes));
        assertEquals("评估吸收可行性：中文输出", new String(bytes, ShellTools.detectCharset(bytes)));
    }

    @Test
    void gbk中文识别为gbk() {
        byte[] bytes = "评估吸收可行性：中文输出".getBytes(GBK);
        assertEquals(GBK, ShellTools.detectCharset(bytes));
        assertEquals("评估吸收可行性：中文输出", new String(bytes, ShellTools.detectCharset(bytes)));
    }

    @Test
    void 纯ascii恒判utf8() {
        byte[] bytes = "exit=0 duration=42ms\r\nTotal: 3 file(s)".getBytes(StandardCharsets.UTF_8);
        assertEquals(StandardCharsets.UTF_8, ShellTools.detectCharset(bytes));
    }

    @Test
    void 空与null回退utf8() {
        assertEquals(StandardCharsets.UTF_8, ShellTools.detectCharset(new byte[0]));
        assertEquals(StandardCharsets.UTF_8, ShellTools.detectCharset(null));
    }

    @Test
    void 混合ascii与gbk中文识别为gbk() {
        // 真实场景：dir 输出的英文骨架 + 中文文件名（GBK）
        byte[] bytes = "2026-12-11  18:00    <DIR>          项目文档\r\n    1024 build.log".getBytes(GBK);
        assertEquals(GBK, ShellTools.detectCharset(bytes));
        assertTrue(new String(bytes, ShellTools.detectCharset(bytes)).contains("项目文档"));
    }

    @Test
    void 二进制噪声不至于选错方向() {
        // 全 0x00 与非法序列：两边都解不好时不应崩溃，回退其一即可（保证可解码返回）
        byte[] bytes = new byte[] {0x00, 0x01, 0x02, (byte) 0xFF, (byte) 0xFE};
        Charset detected = ShellTools.detectCharset(bytes);
        assertTrue(detected.equals(StandardCharsets.UTF_8) || detected.equals(GBK));
        new String(bytes, detected); // 不抛异常
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void 真实cmd中文输出解码正确() throws Exception {
        // 端到端：cmd 的代码页无论 936(GBK) 还是 65001(UTF-8)，自动检测都应解码出正确中文
        Process process = new ProcessBuilder("cmd", "/c", "echo 中文测试输出")
                .redirectErrorStream(true)
                .start();
        byte[] bytes;
        try (var in = process.getInputStream()) {
            bytes = in.readAllBytes();
        }
        process.waitFor();
        String decoded = new String(bytes, ShellTools.detectCharset(bytes));
        assertTrue(decoded.contains("中文测试输出"),
                "应正确解码中文，实际=" + decoded);
    }
}
