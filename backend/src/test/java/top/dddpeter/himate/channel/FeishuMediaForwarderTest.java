package top.dddpeter.himate.channel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FeishuMediaForwarder 纯逻辑单测：引用扫描/剥离/路径解析/类型映射（网络层走降级回执，不在单测覆盖）。 */
class FeishuMediaForwarderTest {

    @TempDir
    Path tempDir;

    // ==================== stripCore：markdown 链接 ====================

    @Test
    void markdown图片链接剥离并收集() throws Exception {
        Files.write(tempDir.resolve("a.png"), new byte[]{1, 2, 3});
        String text = "画好了：\n\n![图](/files/a.png)";
        FeishuMediaForwarder.StripResult r = FeishuMediaForwarder.stripCore(text, tempDir.toString());
        assertEquals("画好了：\n\n[图片已随消息发送]", r.text());
        assertEquals(1, r.refs().size());
        FeishuMediaForwarder.MediaRef ref = r.refs().get(0);
        assertEquals("image", ref.category());
        assertEquals("a.png", ref.fileName());
        assertTrue(ref.forwardable());
    }

    @Test
    void markdown普通文件链接剥离带文件名注记() throws Exception {
        Files.write(tempDir.resolve("1_报告.pptx"), new byte[]{1});
        String text = "PPT 在这：[下载](/files/1_报告.pptx)";
        FeishuMediaForwarder.StripResult r = FeishuMediaForwarder.stripCore(text, tempDir.toString());
        assertEquals("PPT 在这：[文件已随消息发送：1_报告.pptx]", r.text());
        assertEquals("ppt", FeishuMediaForwarder.fileTypeOf(r.refs().get(0).fileName()));
    }

    @Test
    void 媒体收尾链接格式剥离() throws Exception {
        // HiMateService 渠道收尾拼接的格式：正文 + "\n\n[媒体](/files/xxx)"
        Files.write(tempDir.resolve("b.jpg"), new byte[]{1});
        String text = "已为你生成图片。\n\n[image](/files/b.jpg)";
        FeishuMediaForwarder.StripResult r = FeishuMediaForwarder.stripCore(text, tempDir.toString());
        assertEquals("已为你生成图片。\n\n[图片已随消息发送]", r.text());
        assertEquals(1, r.refs().size());
    }

    // ==================== stripCore：裸路径与重叠 ====================

    @Test
    void 裸路径也剥离() throws Exception {
        Files.write(tempDir.resolve("c.png"), new byte[]{1});
        String text = "图在 /files/c.png 记得看";
        FeishuMediaForwarder.StripResult r = FeishuMediaForwarder.stripCore(text, tempDir.toString());
        assertEquals("图在 [图片已随消息发送] 记得看", r.text());
        assertEquals(1, r.refs().size());
    }

    @Test
    void 同URL重复只发一次但注记都替换() throws Exception {
        Files.write(tempDir.resolve("d.png"), new byte[]{1});
        String text = "![一](/files/d.png) 和 ![二](/files/d.png)";
        FeishuMediaForwarder.StripResult r = FeishuMediaForwarder.stripCore(text, tempDir.toString());
        assertEquals("[图片已随消息发送] 和 [图片已随消息发送]", r.text());
        assertEquals(1, r.refs().size());
    }

    @Test
    void 远程URL不动() {
        String text = "看这里 [x](https://example.com/a.png) 和 ![y](https://cdn.example.com/b.jpg)";
        FeishuMediaForwarder.StripResult r = FeishuMediaForwarder.stripCore(text, tempDir.toString());
        assertEquals(text, r.text());
        assertTrue(r.refs().isEmpty());
    }

    // ==================== stripCore：文件不存在与穿越 ====================

    @Test
    void 不存在的文件保留原文() {
        String text = "![缺](/files/nope.png)";
        FeishuMediaForwarder.StripResult r = FeishuMediaForwarder.stripCore(text, tempDir.toString());
        assertEquals(text, r.text());
        assertTrue(r.refs().isEmpty());
    }

    @Test
    void 路径穿越拒绝保留原文() throws Exception {
        Files.write(tempDir.resolve("real.png"), new byte[]{1});
        Path outside = tempDir.getParent().resolve("outside.png");
        Files.write(outside, new byte[]{1});
        String text = "![越界](/files/../outside.png)";
        FeishuMediaForwarder.StripResult r = FeishuMediaForwarder.stripCore(text, tempDir.toString());
        assertEquals(text, r.text());
        assertTrue(r.refs().isEmpty());
    }

    // ==================== stripCore：类型不支持 ====================

    @Test
    void 不支持类型保留原文不进清单() throws Exception {
        Files.write(tempDir.resolve("e.xyz"), new byte[]{1});
        String text = "文件：[x](/files/e.xyz)";
        FeishuMediaForwarder.StripResult r = FeishuMediaForwarder.stripCore(text, tempDir.toString());
        assertEquals(text, r.text());
        assertTrue(r.refs().isEmpty());
    }

    @Test
    void 无files引用快速短路() {
        FeishuMediaForwarder.StripResult r = FeishuMediaForwarder.stripCore("普通文本", tempDir.toString());
        assertEquals("普通文本", r.text());
        assertTrue(r.refs().isEmpty());
        assertNull(FeishuMediaForwarder.stripCore(null, tempDir.toString()).text());
    }

    // ==================== classify / fileTypeOf ====================

    @Test
    void 分类覆盖各家族() {
        assertEquals("image", FeishuMediaForwarder.classify("a.png"));
        assertEquals("image", FeishuMediaForwarder.classify("b.JPEG"));
        assertEquals("file", FeishuMediaForwarder.classify("c.pdf"));
        assertEquals("file", FeishuMediaForwarder.classify("d.pptx"));
        assertEquals("file", FeishuMediaForwarder.classify("e.mp3"));
        assertEquals("file", FeishuMediaForwarder.classify("f.mp4"));
        assertEquals("unsupported", FeishuMediaForwarder.classify("g.md"));
        assertEquals("unsupported", FeishuMediaForwarder.classify("h.xyz"));
        assertEquals("unsupported", FeishuMediaForwarder.classify("noext"));
    }

    @Test
    void 飞书fileType映射() {
        assertEquals("pdf", FeishuMediaForwarder.fileTypeOf("a.pdf"));
        assertEquals("doc", FeishuMediaForwarder.fileTypeOf("b.docx"));
        assertEquals("xls", FeishuMediaForwarder.fileTypeOf("c.xlsx"));
        assertEquals("ppt", FeishuMediaForwarder.fileTypeOf("d.pptx"));
        assertEquals("mp4", FeishuMediaForwarder.fileTypeOf("e.mov"));
        assertEquals("opus", FeishuMediaForwarder.fileTypeOf("f.mp3"));
        assertEquals("opus", FeishuMediaForwarder.fileTypeOf("g.opus"));
    }

    // ==================== resolveLocal ====================

    @Test
    void 解码URL编码文件名() throws Exception {
        Files.write(tempDir.resolve("报告.png"), new byte[]{1});
        Path p = FeishuMediaForwarder.resolveLocal("/files/%E6%8A%A5%E5%91%8A.png", tempDir.toString());
        assertEquals("报告.png", p.getFileName().toString());
    }

    @Test
    void 非files前缀拒绝() {
        assertNull(FeishuMediaForwarder.resolveLocal("https://x/a.png", tempDir.toString()));
    }

    // ==================== FeishuChannel content JSON ====================

    @Test
    void 图片与文件content结构() {
        assertEquals("{\"image_key\":\"img_1\"}", FeishuChannel.imageContent("img_1"));
        assertEquals("{\"file_key\":\"file_1\"}", FeishuChannel.fileContent("file_1"));
        assertEquals("{\"image_key\":\"a\\\"b\"}", FeishuChannel.imageContent("a\"b"));
    }
}
