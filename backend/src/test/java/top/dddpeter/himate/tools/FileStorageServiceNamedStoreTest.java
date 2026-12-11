package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.dddpeter.himate.db.SessionMetaStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 保留原始文件名的落盘（DESIGN-FEISHU-ATTACHMENTS D3）：
 * 落盘名 = {@code {unix_ts}_{清洗后原名}}，同名加 -2/-3；文件名清洗必须挡住路径穿越与非法字符。
 */
class FileStorageServiceNamedStoreTest {

    @TempDir
    Path tmp;

    private FileStorageService newService() {
        SessionMetaStore store = mock(SessionMetaStore.class);
        when(store.getConfig(anyString())).thenReturn(null);
        StoragePathService paths = new StoragePathService(store, tmp.resolve("files").toString());
        return new FileStorageService(paths);
    }

    @Test
    void 中文原名保留且带时间戳前缀() throws Exception {
        FileStorageService fs = newService();
        String name = fs.storeWithName("%PDF".getBytes(StandardCharsets.US_ASCII), "pdf", "季度报告.pdf");
        assertTrue(name.matches("\\d+_季度报告\\.pdf"), name);
        assertTrue(Files.exists(fs.resolve(name)), "落盘文件应真实存在");
    }

    @Test
    void 返回值解析为存储根下的真实文件() throws Exception {
        FileStorageService fs = newService();
        String name = fs.storeWithName("%PDF".getBytes(StandardCharsets.US_ASCII), "pdf", "报告.pdf");
        Path resolved = fs.resolve(name).toAbsolutePath().normalize();
        Path root = Path.of(fs.getRootPath()).toAbsolutePath().normalize();
        assertTrue(resolved.startsWith(root), "落盘文件必须落在存储根内: " + resolved);
        assertTrue(Files.isRegularFile(resolved), "落盘文件应真实存在");
    }

    @Test
    void 路径分隔符被清洗绝不写到根目录之外() throws Exception {
        FileStorageService fs = newService();
        String name = fs.storeWithName("x".getBytes(StandardCharsets.US_ASCII), "pdf", "../../etc/passwd");
        assertFalse(name.contains(".."), name);
        assertFalse(name.contains("/"), name);
        assertFalse(name.contains("\\"), name);
        assertTrue(name.endsWith("_passwd.pdf"), name);
        Path root = fs.resolve("").toAbsolutePath().normalize();
        assertTrue(fs.resolve(name).toAbsolutePath().normalize().startsWith(root), "必须落在存储根内");
    }

    @Test
    void 控制字符与Windows非法字符被剥除() throws Exception {
        FileStorageService fs = newService();
        String name = fs.storeWithName("x".getBytes(StandardCharsets.US_ASCII), "pdf", "a<b>:c\"d|e?f.pdf");
        for (char c : new char[] {'<', '>', ':', '"', '|', '?', '*'}) {
            assertFalse(name.indexOf(c) >= 0, "非法字符应被剥除: " + c + " → " + name);
        }
    }

    @Test
    void 同名连存自动加序号() throws Exception {
        FileStorageService fs = newService();
        String first = fs.storeWithName("a".getBytes(StandardCharsets.US_ASCII), "pdf", "报告.pdf");
        String second = fs.storeWithName("b".getBytes(StandardCharsets.US_ASCII), "pdf", "报告.pdf");
        assertNotEquals(first, second);
        assertTrue(second.contains("_报告-2.pdf"), second);
        assertTrue(Files.exists(fs.resolve(first)));
        assertTrue(Files.exists(fs.resolve(second)), "同名文件不能互相覆盖");
    }

    @Test
    void 扩展名以传入值为准替换原扩展名() throws Exception {
        FileStorageService fs = newService();
        // 名为 .jpg 实为 PDF：落盘扩展名必须跟内容走，不能被原名骗
        String name = fs.storeWithName("%PDF".getBytes(StandardCharsets.US_ASCII), "pdf", "photo.jpg");
        assertTrue(name.endsWith("_photo.pdf"), name);
        assertFalse(name.contains(".jpg"), name);
    }

    @Test
    void 原名为空回落upload() throws Exception {
        FileStorageService fs = newService();
        String name = fs.storeWithName("x".getBytes(StandardCharsets.US_ASCII), "pdf", null);
        assertTrue(name.contains("_upload."), name);
    }

    @Test
    void 原名带下划线不被时间戳前缀误伤() throws Exception {
        FileStorageService fs = newService();
        String name = fs.storeWithName("x".getBytes(StandardCharsets.US_ASCII), "pdf", "my_report.pdf");
        assertTrue(name.endsWith("_my_report.pdf"), name);
        String second = fs.storeWithName("y".getBytes(StandardCharsets.US_ASCII), "pdf", "my_report.pdf");
        assertTrue(second.endsWith("_my_report-2.pdf"), second);
    }
}
