package top.dddpeter.himate.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import jakarta.servlet.http.HttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 管理端点回环过滤：局域网来源 403，回环来源放行，开关关闭时全部放行。
 */
class LocalOnlyFilterTest {

    private static MockHttpServletRequest request(String remoteAddr) {
        MockHttpServletRequest req = new MockHttpServletRequest("PUT", "/api/v1/himate/tools/shell/enabled");
        req.setRemoteAddr(remoteAddr);
        return req;
    }

    @Test
    void 局域网来源被拒绝() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        new LocalOnlyFilter(true).doFilter(request("192.168.1.50"), res, new MockFilterChain());
        assertEquals(HttpServletResponse.SC_FORBIDDEN, res.getStatus());
    }

    @Test
    void 回环来源放行() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        new LocalOnlyFilter(true).doFilter(request("127.0.0.1"), res, chain);
        assertTrue(chain.getRequest() != null, "过滤器链应继续执行");
        assertEquals(200, res.getStatus());
    }

    @Test
    void IPv6回环放行() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        new LocalOnlyFilter(true).doFilter(request("0:0:0:0:0:0:0:1"), res, chain);
        assertTrue(chain.getRequest() != null, "IPv6 回环也应放行");
    }

    @Test
    void 关闭开关后局域网来源放行() throws Exception {
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        new LocalOnlyFilter(false).doFilter(request("10.0.0.9"), res, chain);
        assertTrue(chain.getRequest() != null);
    }

    @Test
    void 空来源视为非本机() {
        assertFalse(LocalOnlyFilter.isLoopback(null));
        assertFalse(LocalOnlyFilter.isLoopback(""));
        assertTrue(LocalOnlyFilter.isLoopback("::1"));
    }
}