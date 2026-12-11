package top.dddpeter.himate.media;

import static org.mockito.Mockito.mock;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.tools.StoragePathService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.dddpeter.himate.tools.FileStorageService;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * MediaStorageService 单测：下载前必须过 {@link top.dddpeter.himate.web.UrlGuard}，
 * 内网/回环地址直接拒（防 SSRF 侧信道）。
 */
class MediaStorageServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void 内网回环地址被拒() {
        MediaStorageService service = new MediaStorageService(new FileStorageService(new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), tempDir.toString())));
        assertNull(service.downloadToLocal("http://127.0.0.1:9/secret.png", "png"),
                "回环地址必须在下载前被拦截");
        assertNull(service.downloadToLocal("http://10.0.0.1/secret.png", "png"),
                "内网地址必须在下载前被拦截");
        assertNull(service.downloadToLocal("file:///etc/passwd", "bin"),
                "非 http/https 协议必须被拦截");
    }
}