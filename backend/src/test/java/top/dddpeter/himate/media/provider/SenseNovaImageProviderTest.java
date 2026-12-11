package top.dddpeter.himate.media.provider;

import static org.mockito.Mockito.mock;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.tools.StoragePathService;
import com.sun.net.httpserver.HttpServer;
import top.dddpeter.himate.media.MediaProviderEntity;
import top.dddpeter.himate.media.MediaRequest;
import top.dddpeter.himate.media.MediaResult;
import top.dddpeter.himate.tools.FileStorageService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SenseNovaImageProvider 响应格式兼容测试：url 响应与 b64_json 响应均能产出可用结果。
 */
class SenseNovaImageProviderTest {

    /** 1x1 红色 PNG 的 Base64。 */
    private static final String TINY_PNG_B64 =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";

    private HttpServer server;
    private volatile String responseBody = "{\"data\":[{\"url\":\"https://cdn.example.com/a.png\"}]}";

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/", exchange -> {
            byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
        System.setProperty("sensenova.test.port", String.valueOf(port));
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        System.clearProperty("sensenova.test.port");
    }

    /** 构造指向本地 stub 服务的 provider（工厂产物形态：直接收实体）。 */
    private SenseNovaImageProvider provider() {
        int port = server.getAddress().getPort();
        MediaProviderEntity entity = new MediaProviderEntity("sensenova", "sensenova", "SenseNova",
                true, 10, "http://localhost:" + port + "/v1/images", "test-key", "sensenova-u1-fast",
                Map.of(), 0L, 0L);
        return new SenseNovaImageProvider(entity, new FileStorageService(new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), tempDir.toString())));
    }

    @Test
    void urlResponseReturnsRemoteUrl() {
        MediaResult result = provider().generate(new MediaRequest("一只猫", null, Map.of()));
        assertTrue(result.success());
        assertEquals("https://cdn.example.com/a.png", result.remoteUrl());
        assertNull(result.localPath());
    }

    @Test
    void b64ResponseSavesToLocalPng() {
        responseBody = "{\"data\":[{\"b64_json\":\"" + TINY_PNG_B64 + "\"}]}";
        MediaResult result = provider().generate(new MediaRequest("一只猫", null, Map.of()));
        assertTrue(result.success(), () -> result.errorMessage());
        assertNull(result.remoteUrl());
        assertNotNull(result.localPath());
        assertTrue(result.localPath().endsWith(".png"));
        assertTrue(tempDir.resolve(result.localPath()).toFile().length() > 0);
        assertArrayEquals(Base64.getDecoder().decode(TINY_PNG_B64),
                readBytes(tempDir.resolve(result.localPath())));
    }

    @Test
    void noUrlNoB64ReturnsTruncatedError() {
        responseBody = "{\"data\":[{\"something\":\"" + "x".repeat(500) + "\"}]}";
        MediaResult result = provider().generate(new MediaRequest("一只猫", null, Map.of()));
        assertFalse(result.success());
        assertNotNull(result.errorMessage());
        assertTrue(result.errorMessage().length() < 300, "错误信息应截断");
    }

    private static byte[] readBytes(Path p) {
        try {
            return java.nio.file.Files.readAllBytes(p);
        } catch (Exception e) {
            return new byte[0];
        }
    }
}
