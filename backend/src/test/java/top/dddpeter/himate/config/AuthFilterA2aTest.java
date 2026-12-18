package top.dddpeter.himate.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockFilterChain;
import top.dddpeter.himate.a2a.A2aAuthenticator;
import top.dddpeter.himate.a2a.A2aIdentity;
import top.dddpeter.himate.a2a.A2aPeerStore;
import top.dddpeter.himate.auth.AgentTokenService;
import top.dddpeter.himate.auth.AuthService;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * AuthFilter 的 A2A peer token 通道单测（PLAN-A2A-V1 #9）：peer token 放行并写身份；无效 token 401。
 */
class AuthFilterA2aTest {

    @TempDir
    Path tempDir;

    private A2aPeerStore newStore() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        top.dddpeter.himate.db.DbConfig.initSchema(jdbc);
        return new A2aPeerStore(jdbc);
    }

    private AuthFilter filter(A2aAuthenticator auth) {
        AuthService authService = org.mockito.Mockito.mock(AuthService.class);
        org.mockito.Mockito.when(authService.verifyToken(org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(false);
        return new AuthFilter(authService, new AgentTokenService(), auth);
    }

    private MockHttpServletRequest req(String uri, String token) {
        MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
        req.setRequestURI(uri);
        req.setRemoteAddr("127.0.0.1");
        if (token != null) {
            req.addHeader("Authorization", "Bearer " + token);
        }
        return req;
    }

    @Test
    void peerToken放行并写入身份属性() throws Exception {
        A2aAuthenticator auth = new A2aAuthenticator(newStore());
        String token = auth.createPeer("peer-a", 60);
        AuthFilter filter = filter(auth);

        MockHttpServletRequest req = req("/a2a", token);
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, new MockFilterChain());

        assertEquals(200, res.getStatus(), "peer token 应放行");
        assertNotNull(req.getAttribute(A2aIdentity.ATTR));
        assertEquals("peer-a", ((A2aIdentity) req.getAttribute(A2aIdentity.ATTR)).name());
    }

    @Test
    void 无效peerToken被拒401() throws Exception {
        A2aAuthenticator auth = new A2aAuthenticator(newStore());
        AuthFilter filter = filter(auth);

        MockHttpServletRequest req = req("/a2a", "not-a-peer-token");
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, new MockFilterChain());

        assertEquals(401, res.getStatus());
        assertNull(req.getAttribute(A2aIdentity.ATTR));
    }

    @Test
    void 非a2a路径不认peerToken() throws Exception {
        A2aAuthenticator auth = new A2aAuthenticator(newStore());
        String token = auth.createPeer("peer-a", 60);
        AuthFilter filter = filter(auth);

        MockHttpServletRequest req = req("/api/v1/himate/a2a/status", token);
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(req, res, new MockFilterChain());

        assertEquals(401, res.getStatus(), "peer token 只走 /a2a 通道，不通用");
    }
}
