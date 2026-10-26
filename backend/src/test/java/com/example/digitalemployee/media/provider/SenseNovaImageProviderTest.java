package com.example.digitalemployee.media.provider;

import com.sun.net.httpserver.HttpServer;
import com.example.digitalemployee.config.MediaProperties;
import com.example.digitalemployee.media.MediaRequest;
import com.example.digitalemployee.media.MediaResult;
import com.example.digitalemployee.tools.FileStorageService;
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

    /** 构造指向本地 stub 服务的 provider。 */
    private SenseNovaImageProvider provider() {
        int port = server.getAddress().getPort();
        MediaProperties props = new MediaProperties();
        MediaProperties.Provider cfg = new MediaProperties.Provider();
        cfg.setApiKey("test-key");
        cfg.setEndpoint("http://localhost:" + port + "/v1/images");
        props.getProviders().put("sensenova", cfg);
        return new SenseNovaImageProvider(props, new FileStorageService(tempDir.toString()));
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
