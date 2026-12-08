package top.dddpeter.himate.channel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FeishuChannel 纯逻辑单测：文本提取/截断/转义 + FeishuSettings 文件读写。 */
class FeishuChannelTest {

    @TempDir
    Path tempDir;

    // ==================== extractText（飞书 content JSON 纯文本提取） ====================

    @Test
    void contentJson取纯文本() {
        assertEquals("你好世界", FeishuChannel.extractText("{\"text\":\"你好世界\"}"));
    }

    @Test
    void contentJson转义还原() {
        assertEquals("行1\n行2\t缩进\"引号\"\\反斜杠",
                FeishuChannel.extractText("{\"text\":\"行1\\n行2\\t缩进\\\"引号\\\"\\\\反斜杠\"}"));
    }

    @Test
    void contentUnicode转义还原() {
        assertEquals("中", FeishuChannel.extractText("{\"text\":\"\\u4e2d\"}"));
    }

    @Test
    void 非文本content回退原文() {
        assertEquals("{\"image_key\":\"k\"}", FeishuChannel.extractText("{\"image_key\":\"k\"}"));
        assertEquals("", FeishuChannel.extractText(null));
    }

    // ==================== truncate / jsonEscape ====================

    @Test
    void 超长文本截断带尾注() {
        String out = FeishuChannel.truncate("x".repeat(5000));
        assertTrue(out.length() < 5000, "应截断到上限内: " + out.length());
        assertTrue(out.endsWith("（内容过长已截断，完整结果见 HiMate 界面）"));
    }

    @Test
    void 不超长不截断() {
        assertEquals("短文本", FeishuChannel.truncate("短文本"));
    }

    @Test
    void jsonEscape特殊字符() {
        assertEquals("a\\\"b\\\\c\\nd\\te",
                FeishuChannel.jsonEscape("a\"b\\c\nd\te"));
        // 控制字符转 unicode 转义
        assertEquals("\\u0001", FeishuChannel.jsonEscape("\u0001"));
    }

    // ==================== FeishuSettings 文件读写 ====================

    @Test
    void 无配置文件时按env默认落盘且权限收紧() throws Exception {
        Path path = tempDir.resolve("channels/feishu.json");
        FeishuSettings s = new FeishuSettings(path.toString(), false, "cli_test", "secret_env");
        assertTrue(Files.exists(path), "首启应落一份默认配置");
        FeishuSettings.Config c = s.current();
        assertFalse(c.enabled());
        assertEquals("cli_test", c.appId());
        assertEquals("secret_env", c.appSecret());
        // POSIX 权限收紧（文件系统支持时）
        try {
            String perms = java.nio.file.attribute.PosixFilePermissions.toString(
                    Files.getPosixFilePermissions(path));
            assertEquals("rw-------", perms, "配置文件应 600");
        } catch (UnsupportedOperationException ignore) {
            // 非 POSIX 文件系统跳过
        }
    }

    @Test    // 单文件多用例场景：读写往返
    void 保存配置写文件且重读一致() throws Exception {
        Path path = tempDir.resolve("channels/feishu.json");
        FeishuSettings s = new FeishuSettings(path.toString(), false, "", "");
        s.save(new FeishuSettings.Config(true, "cli_a", "s1",
                List.of("ou_1", "ou_2"), List.of("oc_x")));
        // 新实例重读同一文件
        FeishuSettings s2 = new FeishuSettings(path.toString(), false, "ignored", "ignored");
        FeishuSettings.Config c = s2.current();
        assertTrue(c.enabled());
        assertEquals("cli_a", c.appId());
        assertEquals(List.of("ou_1", "ou_2"), c.allowedSenderIds());
        assertEquals(List.of("oc_x"), c.allowedChatIds());
    }

    @Test
    void 损坏配置文件按禁用处理不炸启动() throws Exception {
        Path path = tempDir.resolve("channels/feishu.json");
        Files.createDirectories(path.getParent());
        Files.writeString(path, "{not-json");
        FeishuSettings s = new FeishuSettings(path.toString(), true, "cli_x", "s");
        assertFalse(s.current().enabled(), "损坏配置应按禁用处理");
    }
}
