package top.dddpeter.himate.web;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * UrlGuard 单测：SSRF 拦截全路径（纯字面 IP 构造，无网络依赖）。
 *
 * <p>威胁模型见 UrlGuard javadoc：内网/回环/链路本地/云元数据地址必须整条拒绝。
 */
class UrlGuardTest {

    private final UrlGuard guard = new UrlGuard(false);

    // ==================== isPublic 纯函数 ====================

    @Test
    void 回环地址被拒绝() throws Exception {
        assertFalse(UrlGuard.isPublic(InetAddress.getByName("127.0.0.1")));
        assertFalse(UrlGuard.isPublic(InetAddress.getByName("127.1.2.3")));
        assertFalse(UrlGuard.isPublic(InetAddress.getByName("::1")));
    }

    @Test
    void 私网与保留地址被拒绝() throws Exception {
        assertFalse(UrlGuard.isPublic(InetAddress.getByName("10.0.0.1")));
        assertFalse(UrlGuard.isPublic(InetAddress.getByName("172.16.0.1")));
        assertFalse(UrlGuard.isPublic(InetAddress.getByName("172.31.255.255")));
        assertFalse(UrlGuard.isPublic(InetAddress.getByName("192.168.1.1")));
        assertFalse(UrlGuard.isPublic(InetAddress.getByName("0.0.0.0")));
        assertFalse(UrlGuard.isPublic(InetAddress.getByName("169.254.169.254")));   // 云元数据
        assertFalse(UrlGuard.isPublic(InetAddress.getByName("100.64.0.1")));       // CGNAT
        assertFalse(UrlGuard.isPublic(InetAddress.getByName("198.18.0.1")));       // 基准测试段
        assertFalse(UrlGuard.isPublic(InetAddress.getByName("224.0.0.1")));        // 组播
        assertFalse(UrlGuard.isPublic(InetAddress.getByName("fd00::1")));          // IPv6 unique-local
    }

    @Test
    void 公网地址放行() throws Exception {
        assertTrue(UrlGuard.isPublic(InetAddress.getByName("8.8.8.8")));
        assertTrue(UrlGuard.isPublic(InetAddress.getByName("1.1.1.1")));
        assertTrue(UrlGuard.isPublic(InetAddress.getByName("2606:4700:4700::1111")));
    }

    // ==================== check 入口校验 ====================

    @Test
    void 非http协议被拒绝() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> guard.check("ftp://example.com/file"));
        assertTrue(e.getMessage().contains("仅支持 http/https"));
        assertThrows(IllegalArgumentException.class, () -> guard.check("file:///C:/Windows/win.ini"));
    }

    @Test
    void 携带userinfo被拒绝() {
        assertThrows(IllegalArgumentException.class,
                () -> guard.check("http://user:pass@example.com/"));
    }

    @Test
    void 内网直写IP被拒绝() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> guard.check("http://192.168.1.1/admin"));
        assertTrue(e.getMessage().contains("内网"));
        assertThrows(IllegalArgumentException.class, () -> guard.check("http://127.0.0.1:8080/api"));
        assertThrows(IllegalArgumentException.class, () -> guard.check("http://169.254.169.254/meta"));
        assertThrows(IllegalArgumentException.class, () -> guard.check("http://[::1]/"));
    }

    @Test
    void 空与畸形URL被拒绝() {
        assertThrows(IllegalArgumentException.class, () -> guard.check(null));
        assertThrows(IllegalArgumentException.class, () -> guard.check("  "));
        assertThrows(IllegalArgumentException.class, () -> guard.check("http://"));
    }

    @Test
    void 放行回环模式校验通过() {
        // 测试模式（allowLoopback=true）下回环可用；公网 URL 正常返回归一化 URI
        UrlGuard permissive = new UrlGuard(true);
        assertNotNull(permissive.check("http://127.0.0.1:18080/search?q=1"));
        // 但私网/链路本地仍然拒绝——测试豁免只放开回环
        assertThrows(IllegalArgumentException.class,
                () -> permissive.check("http://192.168.1.1/admin"));
        assertThrows(IllegalArgumentException.class,
                () -> permissive.check("http://169.254.169.254/meta"));
    }

    @Test
    void 大小写协议与空格容错() {
        UrlGuard permissive = new UrlGuard(true);
        assertEquals("127.0.0.1", permissive.check("  HTTP://127.0.0.1:1/x  ").getHost());
    }
}
