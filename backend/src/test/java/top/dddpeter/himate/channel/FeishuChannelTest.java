package top.dddpeter.himate.channel;

import com.lark.oapi.service.im.v1.model.MentionEvent;
import com.lark.oapi.service.im.v1.model.UserId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

    // ==================== extractText：post 富文本 ====================

    @Test
    void post富文本递归取文本() {
        String content = """
                {"title":"周报","post":{"zh-cn":{"content":[[
                    {"tag":"text","text":"第一段"},
                    {"tag":"a","text":"链接","href":"https://x"}
                ],[
                    {"tag":"text","text":"第二段"}
                ]]}}}
                """;
        assertEquals("周报\n第一段链接\n第二段", FeishuChannel.extractText(content).strip());
    }

    @Test
    void post无标题前置不带空行() {
        String content = """
                {"post":{"en_us":{"content":[[{"tag":"text","text":"hello"}]]}}}
                """;
        assertEquals("hello", FeishuChannel.extractText(content));
    }

    @Test
    void post结构损坏回退原提取路径() {
        // post 键存在但结构不是富文本（content 缺失）→ 递归取不到文本 → 回退 {"text":...} 路径
        assertEquals("兜底", FeishuChannel.extractText("{\"post\":{},\"text\":\"兜底\"}"));
    }

    // ==================== extractText：附件字段提取（PLAN-FEISHU-UPGRADE §二.7） ====================

    @Test
    void 附件key与文件名提取() {
        assertEquals("img_k", FeishuChannel.extractFileKey("image", "{\"image_key\":\"img_k\"}"));
        assertEquals("file_k", FeishuChannel.extractFileKey("file", "{\"file_key\":\"file_k\",\"file_name\":\"a.pdf\"}"));
        assertEquals("file_k", FeishuChannel.extractFileKey("media", "{\"file_key\":\"file_k\"}"));
        assertNull(FeishuChannel.extractFileKey("text", "{\"text\":\"hi\"}"));
        assertNull(FeishuChannel.extractFileKey("image", "not-json"));
        assertEquals("a.pdf", FeishuChannel.extractFileName("file", "{\"file_key\":\"k\",\"file_name\":\"a.pdf\"}"));
        assertNull(FeishuChannel.extractFileName("image", "{\"image_key\":\"k\"}"));
        assertNull(FeishuChannel.extractFileName("file", "{\"file_key\":\"k\"}"));
    }

    // ==================== 附件类型判定（PLAN-FEISHU-UPGRADE §二.7） ====================

    @Test
    void 附件类型判定() {
        assertTrue(FeishuChannel.isAttachmentType("image"));
        assertTrue(FeishuChannel.isAttachmentType("file"));
        assertTrue(FeishuChannel.isAttachmentType("media"));
        assertTrue(FeishuChannel.isAttachmentType("audio"));
        assertFalse(FeishuChannel.isAttachmentType("text"));
        assertFalse(FeishuChannel.isAttachmentType("post"));
        assertFalse(FeishuChannel.isAttachmentType(null));
    }

    // ==================== toEpochMs（时间口径归一） ====================

    @Test
    void 时间口径归一到毫秒() {
        assertEquals(1700000000000L, FeishuChannel.toEpochMs("1700000000000", 1L), "13 位已是 ms");
        assertEquals(1700000000000L, FeishuChannel.toEpochMs("1700000000", 1L), "10 位按秒补 000");
        assertEquals(1L, FeishuChannel.toEpochMs("garbage", 1L), "解析失败回退 fallback");
        assertEquals(1L, FeishuChannel.toEpochMs(null, 1L));
    }

    // ==================== chunkText（分段发送） ====================

    @Test
    void 超长无断点硬切() {
        String text = "字".repeat(10001);
        List<String> chunks = FeishuChannel.chunkText(text, 4000);
        assertEquals(3, chunks.size());
        for (String chunk : chunks) {
            assertTrue(chunk.length() <= 4000, "每片应 ≤4000: " + chunk.length());
        }
        assertEquals(10001, chunks.stream().mapToInt(String::length).sum(), "拼回应还原全长");
    }

    @Test
    void 超长优先换行断点() {
        String text = "a".repeat(3000) + "\n" + "b".repeat(3000);
        List<String> chunks = FeishuChannel.chunkText(text, 4000);
        assertEquals(2, chunks.size());
        assertEquals("a".repeat(3000), chunks.get(0));
        assertEquals("b".repeat(3000), chunks.get(1));
    }

    @Test
    void 超长次选空格断点() {
        String text = "word ".repeat(1200).trim();
        List<String> chunks = FeishuChannel.chunkText(text, 4000);
        assertTrue(chunks.size() >= 2);
        for (String chunk : chunks) {
            assertTrue(chunk.length() <= 4000);
            assertFalse(chunk.startsWith(" "), "断点应吃掉空格");
            assertFalse(chunk.endsWith(" "));
        }
    }

    @Test
    void 不超长单片返回() {
        assertEquals(List.of("短文本"), FeishuChannel.chunkText("短文本", 4000));
        assertEquals(List.of(), FeishuChannel.chunkText(null, 4000));
        assertEquals(List.of(), FeishuChannel.chunkText("   ", 4000));
    }

    // ==================== mention 判定与占位符剥离（群聊 @ 触发，2026-12-10-feishu-group-mention Task 2） ====================

    /** 测试辅助：构造一个 openId 指向的 mention 事件。 */
    private static MentionEvent mentionOf(String openId) {
        UserId id = new UserId();
        id.setOpenId(openId);
        return MentionEvent.newBuilder().id(id).build();
    }

    @Test
    void 群聊mention命中机器人() {
        MentionEvent[] mentions = {mentionOf("ou_bot"), mentionOf("ou_1")};
        assertTrue(FeishuChannel.isBotMentioned(mentions, "ou_bot"));
    }

    @Test
    void 群聊mention非机器人不命中() {
        MentionEvent[] mentions = {mentionOf("ou_1"), mentionOf("ou_2")};
        assertFalse(FeishuChannel.isBotMentioned(mentions, "ou_bot"));
    }

    @Test
    void mentions空或botId空一律不命中() {
        assertFalse(FeishuChannel.isBotMentioned(null, "ou_bot"), "mentions null fail-closed");
        assertFalse(FeishuChannel.isBotMentioned(new MentionEvent[0], "ou_bot"), "空数组 fail-closed");
        assertFalse(FeishuChannel.isBotMentioned(new MentionEvent[]{mentionOf("ou_bot")}, " "), "botId blank fail-closed");
        assertFalse(FeishuChannel.isBotMentioned(new MentionEvent[]{mentionOf("ou_bot")}, null), "botId null fail-closed");
        assertFalse(FeishuChannel.isBotMentioned(new MentionEvent[]{new MentionEvent()}, "ou_bot"), "id 对象缺失不炸不命中");
    }

    @Test
    void 剥mention占位符() {
        assertEquals("你好", FeishuChannel.stripMentionPlaceholders("@_user_1 你好"));
        assertEquals("帮我", FeishuChannel.stripMentionPlaceholders("@_user_10 帮我"), "@_user_10 不被误剥");
        assertEquals("看  这个", FeishuChannel.stripMentionPlaceholders("@_user_1 看 @_user_2 这个"), "多人提及剥空");
        assertEquals("原样保留", FeishuChannel.stripMentionPlaceholders("原样保留"));
        assertEquals("", FeishuChannel.stripMentionPlaceholders(null));
    }

    @Test
    void botInfo响应解析openId() {
        assertEquals("ou_x", FeishuChannel.extractBotOpenId("{\"code\":0,\"bot\":{\"open_id\":\"ou_x\"}}"));
        assertNull(FeishuChannel.extractBotOpenId("{\"code\":99991663,\"msg\":\"forbidden\"}"), "code≠0 → null");
        assertNull(FeishuChannel.extractBotOpenId("not-json"), "结构异常 → null");
        assertNull(FeishuChannel.extractBotOpenId(null), "null → null");
    }

    // ==================== jsonEscape ====================

    @Test
    void jsonEscape特殊字符() {
        assertEquals("a\\\"b\\\\c\\nd\\te",
                FeishuChannel.jsonEscape("a\"b\\c\nd\te"));
        // 控制字符转 unicode 转义
        assertEquals("\\u0001", FeishuChannel.jsonEscape("\u0001"));
    }

    // ==================== 状态机（PLAN-FEISHU-UPGRADE §二.6） ====================

    @Test
    void start未启用抛错且状态disabled带面向人文案() {
        FeishuChannel ch = new FeishuChannel(new FeishuSettings(
                tempDir.resolve("channels/fs.json").toString(), false, "", ""));
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> ch.start(msg -> { }));
        assertTrue(ex.getMessage().contains("凭证缺失"), ex.getMessage());
        assertEquals("disabled", ch.status().get("state"));
        assertNotNull(ch.status().get("lastError"), "失败文案应暴露给设置页");
    }

    @Test
    void 停止后状态回disabled() {
        FeishuChannel ch = new FeishuChannel(new FeishuSettings(
                tempDir.resolve("channels/fs2.json").toString(), false, "", ""));
        ch.stop();
        assertEquals("disabled", ch.status().get("state"));
        assertFalse(ch.status().containsKey("lastError"), "正常停止无错误文案");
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
        s.save(new FeishuSettings.Config(true, "cli_a", "s1", Boolean.TRUE, Boolean.TRUE,
                List.of("ou_1", "ou_2"), List.of("oc_x")));
        // 新实例重读同一文件
        FeishuSettings s2 = new FeishuSettings(path.toString(), false, "ignored", "ignored");
        FeishuSettings.Config c = s2.current();
        assertTrue(c.enabled());
        assertEquals("cli_a", c.appId());
        assertTrue(c.streamingEnabled());
        assertTrue(c.groupMentionEnabled(), "groupMention 往返一致");
        assertEquals(List.of("ou_1", "ou_2"), c.allowedSenderIds());
        assertEquals(List.of("oc_x"), c.allowedChatIds());
    }

    @Test    // PLAN-FEISHU-STREAMING-CARD §四：旧配置缺字段默认开启；显式关闭后不被表单回写翻转
    void streaming缺字段默认开启且显式关闭保持() throws Exception {
        Path path = tempDir.resolve("channels/streaming.json");
        Files.createDirectories(path.getParent());
        // 模拟旧版本 feishu.json（无 streaming 字段）
        Files.writeString(path, "{\"enabled\":true,\"appId\":\"cli_a\",\"appSecret\":\"s1\","
                + "\"allowedSenderIds\":[],\"allowedChatIds\":[]}");
        FeishuSettings s = new FeishuSettings(path.toString(), false, "", "");
        assertTrue(s.current().streamingEnabled(), "旧配置缺字段默认开启");
        // 显式关闭
        s.save(new FeishuSettings.Config(true, "cli_a", "s1", Boolean.FALSE, Boolean.FALSE, List.of(), List.of()));
        assertFalse(s.current().streamingEnabled());
        // 表单回写缺 streaming 字段 → 沿用当前值（保持关闭，不翻转）
        s.save(new FeishuSettings.Config(true, "cli_a", "s1", null, null, List.of(), List.of()));
        assertFalse(s.current().streamingEnabled(), "save 缺字段沿用当前值");
    }

    @Test    // 群聊 @ 开关：旧配置缺字段默认关；显式开启后不被表单回写翻转（镜像 streaming 测试口径）
    void groupMention缺字段默认关且显式开启保持() throws Exception {
        Path path = tempDir.resolve("channels/group-mention.json");
        Files.createDirectories(path.getParent());
        // 模拟旧版本 feishu.json（无 groupMention 字段）
        Files.writeString(path, "{\"enabled\":true,\"appId\":\"cli_a\",\"appSecret\":\"s1\","
                + "\"allowedSenderIds\":[],\"allowedChatIds\":[]}");
        FeishuSettings s = new FeishuSettings(path.toString(), false, "", "");
        assertFalse(s.current().groupMentionEnabled(), "旧配置缺字段默认关（新能力保守）");
        // 显式开启
        s.save(new FeishuSettings.Config(true, "cli_a", "s1", Boolean.TRUE, Boolean.TRUE,
                List.of(), List.of()));
        assertTrue(s.current().groupMentionEnabled());
        // 表单回写缺 groupMention 字段 → 沿用当前值（保持开启，不翻转）
        s.save(new FeishuSettings.Config(true, "cli_a", "s1", Boolean.TRUE, null,
                List.of(), List.of()));
        assertTrue(s.current().groupMentionEnabled(), "save 缺字段沿用当前值");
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
