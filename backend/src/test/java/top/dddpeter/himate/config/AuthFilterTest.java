package top.dddpeter.himate.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import top.dddpeter.himate.auth.AgentTokenService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** AuthFilter 白名单与 Bearer 解析单测（纯静态逻辑）+ agent 回环凭证通道（AgentTokenService 静态判定）。 */
class AuthFilterTest {

    @Test
    @DisplayName("白名单: 非/api路径、auth自身、ready端点放行; 其余/api全要token")
    void exemption() {
        assertTrue(AuthFilter.isExempt("/"), "SPA 首页");
        assertTrue(AuthFilter.isExempt("/index.html"), "SPA 页面");
        assertTrue(AuthFilter.isExempt("/assets/app.js"), "前端静态资源");
        assertTrue(AuthFilter.isExempt("/api/v1/himate/auth/login"), "登录自身");
        assertTrue(AuthFilter.isExempt("/api/v1/himate/auth/status"), "登录状态");
        assertTrue(AuthFilter.isExempt("/api/v1/himate/runtime/ready"), "壳轮询");
        assertTrue(AuthFilter.isExempt("/api/health"), "免认证存活探测");
        assertFalse(AuthFilter.isExempt("/api/healthx"), "health 前缀混淆路径不豁免");
        assertFalse(AuthFilter.isExempt("/api/health/deep"), "探测路径子路径不豁免");
        assertFalse(AuthFilter.isExempt("/api/v1/himate/health"), "标准健康检查仍要 token");
        assertTrue(AuthFilter.isExempt("/api/v1/himate/terminal/ws"), "终端 WS 握手（鉴权由 handler 首条消息补位）");
        assertFalse(AuthFilter.isExempt("/api/v1/himate/terminal/status"), "终端设置接口仍要 token");
        assertFalse(AuthFilter.isExempt("/api/v1/himate/terminal/wsx"), "终端 WS 前缀混淆路径不豁免");
        assertFalse(AuthFilter.isExempt("/api/v1/himate/chat/stream"), "聊天流式要 token");
        assertFalse(AuthFilter.isExempt("/api/v1/himate/fs/list"), "文件接口要 token");
        assertFalse(AuthFilter.isExempt("/api/v1/himate/shell/exec"), "命令接口要 token");
        assertFalse(AuthFilter.isExempt("/api/v1/himate/authx/other"), "auth 前缀混淆路径不豁免");
        assertTrue(AuthFilter.isExempt(null), "空 URI 放行由后续处理");
    }

    @Test
    @DisplayName("A2A: Agent Card 免鉴权，/a2a 与状态/确认端点仍要 token")
    void a2aExemption() {
        assertTrue(AuthFilter.isExempt("/.well-known/agent-card.json"), "Agent Card 免鉴权");
        assertFalse(AuthFilter.isExempt("/a2a"), "JSON-RPC 端点要 token（非 /api/ 前缀须显式收回）");
        assertFalse(AuthFilter.isExempt("/api/v1/himate/a2a/status"), "状态端点要 token");
        assertFalse(AuthFilter.isExempt("/api/v1/himate/a2a/tasks/t1/confirm"), "确认回传要 token");
    }

    @Test
    @DisplayName("Bearer 解析: 标准/大小写/空值/无Bearer前缀")
    void bearerParsing() {
        assertEquals("tok1", AuthFilter.bearerOf("Bearer tok1"));
        assertEquals("tok1", AuthFilter.bearerOf("bearer tok1"), "大小写不敏感");
        assertEquals("tok1", AuthFilter.bearerOf("BEARER  tok1 "), "多空格容错");
        assertEquals(null, AuthFilter.bearerOf(null));
        assertEquals(null, AuthFilter.bearerOf(""));
        assertEquals(null, AuthFilter.bearerOf("Basic dXNlcjpwYXNz"), "非 Bearer 不解析");
        assertEquals(null, AuthFilter.bearerOf("Bearer   "), "空 token 视为无");
    }

    @Test
    @DisplayName("X-Agent-Token 回环凭证: 回环源+匹配放行, 非回环源拒绝")
    void agentToken() {
        AgentTokenService agentTokenService = new AgentTokenService();
        String validToken = agentTokenService.token(); // 获取实例的真实 token

        // 回环源 + 有效 token -> 放行
        assertTrue(agentTokenService.matches("127.0.0.1", validToken));
        assertTrue(agentTokenService.matches("::1", validToken));
        assertTrue(agentTokenService.matches("0:0:0:0:0:0:0:1", validToken));

        // 非回环地址 -> 拒绝
        assertFalse(agentTokenService.matches("192.168.1.1", validToken));
        assertFalse(agentTokenService.matches("10.0.0.1", validToken));

        // token 不匹配 -> 拒绝
        assertFalse(agentTokenService.matches("127.0.0.1", "b".repeat(64)));

        // null/空 token -> 拒绝
        assertFalse(agentTokenService.matches("127.0.0.1", null));
        assertFalse(agentTokenService.matches("127.0.0.1", ""));
    }
}
