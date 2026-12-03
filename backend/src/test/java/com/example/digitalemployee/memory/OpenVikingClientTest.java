package com.example.digitalemployee.memory;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * OpenVikingClient 契约与降级测试（JDK HttpServer 模拟服务）。
 */
class OpenVikingClientTest {

    private HttpServer server;
    private int port;
    private volatile String lastBody = "";
    private volatile int statusCode = 200;
    private volatile String responseBody =
            "{\"status\":\"ok\",\"result\":{\"memories\":[{\"uri\":\"viking://a\",\"score\":0.9,\"abstract\":\"记忆摘要\"}]}}";

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        port = server.getAddress().getPort();
        server.createContext("/", exchange -> {
            lastBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] body = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(statusCode, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private OpenVikingClient client() {
        return new OpenVikingClient("http://localhost:" + port, "", "test", 5);
    }

    @Test
    void searchParsesMemories() {
        List<OpenVikingClient.MemoryHit> hits = client().search("部署在哪");
        assertEquals(1, hits.size());
        assertEquals("viking://a", hits.get(0).uri());
        assertEquals(0.9, hits.get(0).score(), 0.001);
        assertEquals("记忆摘要", hits.get(0).abstractText());
        assertTrue(lastBody.contains("部署在哪"));
    }

    @Test
    void searchDegradesToEmptyOnServerError() {
        statusCode = 500;
        assertTrue(client().search("anything").isEmpty());
    }

    @Test
    void searchDegradesToEmptyOnUnreachableServer() {
        OpenVikingClient dead = new OpenVikingClient("http://localhost:1", "", "test", 5);
        assertTrue(dead.search("anything").isEmpty());
    }

    @Test
    void saveReturnsTrueOnOk() {
        assertTrue(client().save("assistant", "记住这个事实"));
        assertTrue(lastBody.contains("记住这个事实"));
    }

    @Test
    void saveReturnsFalseOnServerError() {
        statusCode = 500;
        assertFalse(client().save("assistant", "x"));
    }
}
