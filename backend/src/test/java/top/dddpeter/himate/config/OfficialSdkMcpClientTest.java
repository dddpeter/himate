package top.dddpeter.himate.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** OfficialSdkMcpClient 装载期校验（评审 P2-3）：非法自定义头在构造时 fail-fast，不留到调用时炸。 */
class OfficialSdkMcpClientTest {

    @Test
    void headerValueWithCrlfRejectedAtConstruction() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                new OfficialSdkMcpClient("srv", "http://127.0.0.1:1", "/mcp",
                        Duration.ofSeconds(1), Map.of("Authorization", "Bearer x\r\nEvil: 1")));
        assertTrue(ex.getMessage().contains("srv"), "错误信息应带 server 名: " + ex.getMessage());
        assertTrue(ex.getMessage().contains("Authorization"), "错误信息应带头名: " + ex.getMessage());
    }

    @Test
    void blankHeaderKeyRejectedAtConstruction() {
        assertThrows(IllegalArgumentException.class, () ->
                new OfficialSdkMcpClient("srv", "http://127.0.0.1:1", "/mcp",
                        Duration.ofSeconds(1), Map.of(" ", "v")));
    }

    @Test
    void nullHeaderValueRejectedAtConstruction() {
        Map<String, String> headers = new java.util.HashMap<>();
        headers.put("X-Key", null);
        assertThrows(IllegalArgumentException.class, () ->
                new OfficialSdkMcpClient("srv", "http://127.0.0.1:1", "/mcp",
                        Duration.ofSeconds(1), headers));
    }
}
