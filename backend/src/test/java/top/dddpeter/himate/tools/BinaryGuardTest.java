package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link BinaryGuard} 单测（PLAN-GIT-BINARY-POLICY）：分类表、大小分档、缺失路径降级。
 *
 * <p>分类是纯扩展名逻辑，用 {@link CsvSource} 表驱动；大小分档要真建文件（判定读 {@code Files.size}），
 * 但用稀疏文件（{@code RandomAccessFile.setLength}）避免真写 10MB 到磁盘。
 */
class BinaryGuardTest {

    @TempDir
    Path tempDir;

    // ==================== 分类 ====================

    @ParameterizedTest
    @CsvSource({
            // 图片
            "a.png, DATA_ASSET",
            "a.jpg, DATA_ASSET",
            "a.jpeg, DATA_ASSET",
            "a.gif, DATA_ASSET",
            "a.webp, DATA_ASSET",
            "a.ico, DATA_ASSET",
            "a.svg, DATA_ASSET",
            // 办公文档
            "a.pdf, DATA_ASSET",
            "a.docx, DATA_ASSET",
            "a.xlsx, DATA_ASSET",
            "a.pptx, DATA_ASSET",
            // 字体（本项目内嵌字体是硬需求）
            "a.woff2, DATA_ASSET",
            "a.woff, DATA_ASSET",
            "a.ttf, DATA_ASSET",
            // 大小写不敏感
            "a.PNG, DATA_ASSET",
            "a.Woff2, DATA_ASSET",
    })
    void dataAssetExtensionsAreClassified(String name, String expected) throws Exception {
        Path f = makeFile(name, new byte[] {'x'});
        assertEquals(BinaryGuard.Kind.valueOf(expected), BinaryGuard.classify(f), name);
    }

    @ParameterizedTest
    @CsvSource({
            "a.exe, OPAQUE",
            "a.dll, OPAQUE",
            "a.so, OPAQUE",
            "a.dylib, OPAQUE",
            "a.class, OPAQUE",
            "a.jar, OPAQUE",
            "a.wasm, OPAQUE",
            "a.pyc, OPAQUE",
            "a.ko, OPAQUE",
            "a.o, OPAQUE",
            "a.bin, OPAQUE",
            "a.EXE, OPAQUE",
    })
    void opaqueExtensionsAreClassified(String name, String expected) throws Exception {
        Path f = makeFile(name, new byte[] {'x'});
        assertEquals(BinaryGuard.Kind.valueOf(expected), BinaryGuard.classify(f), name);
    }

    @ParameterizedTest
    @CsvSource({
            "a.java, TEXT",
            "a.md, TEXT",
            "pom.xml, TEXT",
            "a.ts, TEXT",
            "a.json, TEXT",
    })
    void textExtensionsAreClassified(String name, String expected) throws Exception {
        // 内容本身是纯文本 → 扩展名不在两张表里时回退嗅探也不会判成二进制
        Path f = makeFile(name, "hello world\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(BinaryGuard.Kind.valueOf(expected), BinaryGuard.classify(f), name);
    }

    /** 未知扩展名 + 头部含 NUL → 回退嗅探判 OPAQUE（扩展名表之外的二进制不放过）。 */
    @Test
    void unknownExtensionWithNulFallsBackToSniff() throws Exception {
        Path f = makeFile("weird.zzz", new byte[] {'a', 0, 'b'});
        assertEquals(BinaryGuard.Kind.OPAQUE, BinaryGuard.classify(f));
    }

    /** 无扩展名 + 含 NUL → 同样回退嗅探。 */
    @Test
    void noExtensionWithNulFallsBackToSniff() throws Exception {
        Path f = makeFile("blob", new byte[] {'a', 0, 'b'});
        assertEquals(BinaryGuard.Kind.OPAQUE, BinaryGuard.classify(f));
    }

    /** 扩展名优先于内容：.png 即使头部没 NUL 也按数据资产处理，不被嗅探降级。 */
    @Test
    void extensionWinsOverSniffForDataAsset() throws Exception {
        Path f = makeFile("clean.png", "no nul here\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(BinaryGuard.Kind.DATA_ASSET, BinaryGuard.classify(f));
    }

    // ==================== review：分档判定 ====================

    @Test
    void reviewPassesTextFile() throws Exception {
        Path f = makeFile("a.md", "hello\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertNull(BinaryGuard.review(f));
    }

    /** 正常大小的 PNG —— 本次修复的核心：曾因含 NUL 被一律拒绝。 */
    @Test
    void reviewPassesNormalSizedPng() throws Exception {
        // 写入真实 PNG 头部（含 NUL）：旧口径必被拒，新口径按扩展名放行
        Path f = makeFile("favicon-192.png",
                new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0});
        assertNull(BinaryGuard.review(f), "含 NUL 的 PNG 应放行");
    }

    @Test
    void reviewRejectsDataAssetOverLimit() throws Exception {
        Path f = sparseFile("huge.png", BinaryGuard.MAX_DATA_ASSET_BYTES + 1);
        String reason = BinaryGuard.review(f);
        assertNotNull(reason);
        assertTrue(reason.contains("数据资产"), reason);
    }

    @Test
    void reviewPassesDataAssetJustUnderLimit() throws Exception {
        Path f = sparseFile("ok.png", BinaryGuard.MAX_DATA_ASSET_BYTES);
        assertNull(BinaryGuard.review(f), "刚好等于上限应放行");
    }

    /** OPAQUE 不看大小：1 字节的 .exe 也拒。 */
    @Test
    void reviewRejectsOpaqueRegardlessOfSize() throws Exception {
        Path f = makeFile("tiny.exe", new byte[] {'M', 'Z'});
        String reason = BinaryGuard.review(f);
        assertNotNull(reason);
        assertTrue(reason.contains("二进制"), reason);
    }

    @Test
    void reviewRejectsTextOverOtherLimit() throws Exception {
        // 必须写真实文本：稀疏文件内容是全 NUL，会走回退嗅探被判 OPAQUE，测不到「文本超限」这一档
        Path f = textFile("big.txt", BinaryGuard.MAX_OTHER_BYTES + 1024);
        String reason = BinaryGuard.review(f);
        assertNotNull(reason);
        assertTrue(reason.contains("超过"), reason);
    }

    /** 两个阈值确实不同：数据资产上限大于未知类型上限（11MB 的 png 放行，11MB 的 txt 拒绝）。 */
    @Test
    void dataAssetLimitIsLargerThanOtherLimit() {
        assertTrue(BinaryGuard.MAX_DATA_ASSET_BYTES > BinaryGuard.MAX_OTHER_BYTES,
                "数据资产上限应大于未知类型上限");
    }

    // ==================== 边界 ====================

    /** 不存在的路径：无法判定就放行，不在提交链路上抛异常。 */
    @Test
    void reviewPassesMissingPath() {
        assertNull(BinaryGuard.review(tempDir.resolve("does-not-exist.png")));
    }

    @Test
    void reviewPassesNullPath() {
        assertNull(BinaryGuard.review(null));
    }

    /** 目录不是文件：放行（git 不会把目录写进树）。 */
    @Test
    void reviewPassesDirectory() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("sub"));
        assertNull(BinaryGuard.review(dir));
    }

    // ==================== 辅助 ====================

    private Path makeFile(String name, byte[] content) throws Exception {
        Path f = tempDir.resolve(name);
        Files.createDirectories(f.getParent());
        Files.write(f, content);
        return f;
    }

    /** 稀疏文件：只设长度不真写字节，避免测试里落 10MB 到磁盘。 */
    private Path sparseFile(String name, long size) throws Exception {
        Path f = tempDir.resolve(name);
        Files.createDirectories(f.getParent());
        try (var raf = new java.io.RandomAccessFile(f.toFile(), "rw")) {
            raf.setLength(size);
        }
        return f;
    }

    /** 指定大小的纯文本文件：内容必须是可打印字符，否则回退嗅探会判成 OPAQUE。 */
    private Path textFile(String name, long size) throws Exception {
        Path f = tempDir.resolve(name);
        Files.createDirectories(f.getParent());
        byte[] content = new byte[(int) size];
        java.util.Arrays.fill(content, (byte) 'a');
        Files.write(f, content);
        return f;
    }
}
