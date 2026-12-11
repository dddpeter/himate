package top.dddpeter.himate.channel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.tools.FileStorageService;
import top.dddpeter.himate.tools.StoragePathService;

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
 * 保留原始文件名的落盘（DESIGN-FEISHU-ATTACHMENTS D3 / 审查重点 2 文件名注入防护）：
 * 落盘名 = {@code {unix_ts}_{清洗后主体}.{extension}}，同名加 {@code -2}/{@code -3}；
 * 原名里的路径分隔符与 Windows 非法字符必须被剥掉，落盘文件必须落在存储根内。
 */
class FileStorageServiceNamedStoreTest {

    @TempDir
    Path tmp;

    /** 用临时目录造一个 StoragePathService 替身（构造器注入 + mock SessionMetaStore）。 */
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
    }

    @Test
    void 路径穿越被清洗文件名不含点和斜杠() throws Exception {
        FileStorageService fs = newService();
        String name = fs.storeWithName("x".getBytes(StandardCharsets.US_ASCII), "pdf", "../../evil.pdf");
        assertFalse(name.contains(".."), name);
        assertFalse(name.contains("/"), name);
        assertFalse(name.contains("\\"), name);
    }

    @Test
    void 同名连存第二次带序号() throws Exception {
        FileStorageService fs = newService();
        String first = fs.storeWithName("a".getBytes(StandardCharsets.US_ASCII), "pdf", "报告.pdf");
        String second = fs.storeWithName("b".getBytes(StandardCharsets.US_ASCII), "pdf", "报告.pdf");
        assertNotEquals(first, second);
        assertTrue(second.contains("_报告-2.pdf"), second);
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
    void 扩展名以传入值为准替换原扩展名() throws Exception {
        FileStorageService fs = newService();
        // 名为 .jpg 实为 PDF：扩展名跟内容走，不能被原名骗
        String name = fs.storeWithName("%PDF".getBytes(StandardCharsets.US_ASCII), "pdf", "photo.jpg");
        assertTrue(name.endsWith("_photo.pdf"), name);
        assertFalse(name.contains(".jpg"), name);
    }

    @Test
    void 原名清洗后为空回落upload() throws Exception {
        FileStorageService fs = newService();
        String name = fs.storeWithName("x".getBytes(StandardCharsets.US_ASCII), "pdf", "   ");
        assertTrue(name.contains("_upload."), name);
    }

    @Test
    void 控制字符与Windows非法字符被剥除() throws Exception {
        FileStorageService fs = newService();
        String name = fs.storeWithName("x".getBytes(StandardCharsets.US_ASCII), "pdf", "a<b>:c\"d|e?f.pdf");
        for (char c : new char[] {'<', '>', ':', '"', '|', '?', '*'}) {
            assertFalse(name.indexOf(c) >= 0, "非法字符应被剥除: " + c + " → " + name);
        }
    }
}
