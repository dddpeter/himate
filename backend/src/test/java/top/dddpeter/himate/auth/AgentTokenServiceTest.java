package top.dddpeter.himate.auth;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** AgentTokenService 单测：凭证形态/稳定性、回环判定、常量时间比较、base URL 端口感知。 */
class AgentTokenServiceTest {

    @Test
    @DisplayName("凭证: 64位hex、进程内稳定、实例间不同")
    void tokenShape() {
        AgentTokenService s1 = new AgentTokenService();
        String token = s1.token();
        assertEquals(64, token.length(), "32 字节 = 64 hex");
        assertTrue(token.matches("[0-9a-f]{64}"), "小写 hex: " + token);
        assertEquals(token, s1.token(), "进程内多次取值稳定");
        assertNotEquals(token, new AgentTokenService().token(), "不同实例凭证不同");
    }

    @Test
    @DisplayName("matches: 回环+对凭证放行; 错凭证/非回环/空值全拒")
    void matchesGate() {
        AgentTokenService s = new AgentTokenService();
        String t = s.token();
        assertTrue(s.matches("127.0.0.1", t), "回环 IPv4 + 对凭证");
        assertTrue(s.matches("::1", t), "回环 IPv6 压缩形态");
        assertTrue(s.matches("0:0:0:0:0:0:0:1", t), "回环 IPv6 完整形态");
        assertFalse(s.matches("127.0.0.1", t + "0"), "凭证不匹配");
        assertFalse(s.matches("127.0.0.1", "xx"), "伪造凭证");
        assertFalse(s.matches("192.168.1.7", t), "局域网来源即使凭证对也拒");
        assertFalse(s.matches("127.0.0.1", null), "空头拒");
        assertFalse(s.matches("127.0.0.1", ""), "空白头拒");
        assertFalse(s.matches(null, t), "来源未知拒");
    }

    @Test
    @DisplayName("isLoopback: 仅 IPv4/IPv6 回环三形态; 转发头伪造来源不适用(此处只看 remoteAddr)")
    void loopbackOnly() {
        assertTrue(AgentTokenService.isLoopback("127.0.0.1"));
        assertTrue(AgentTokenService.isLoopback("::1"));
        assertTrue(AgentTokenService.isLoopback("0:0:0:0:0:0:0:1"));
        assertFalse(AgentTokenService.isLoopback("192.168.1.7"), "局域网");
        assertFalse(AgentTokenService.isLoopback("127.0.0.2"), "127 段非 .1 不放（X-Forwarded-For 场景不存在， remoteAddr 即真实内核栈地址）");
        assertFalse(AgentTokenService.isLoopback(null));
        assertFalse(AgentTokenService.isLoopback(""));
    }

    @Test
    @DisplayName("baseUrl: 端口事件后生效; 未初始化返回空串")
    void baseUrlPort() {
        AgentTokenService s = new AgentTokenService();
        assertEquals("", s.baseUrl(), "WebServer 未初始化时无 base URL");
        s.bindPort(18093);
        assertEquals("http://127.0.0.1:18093", s.baseUrl(), "桌面版顺延端口也要拿准");
    }
}
