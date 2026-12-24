package top.dddpeter.himate.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Agent 回环凭证（PLAN-AUTH 补充通道）：agent 通过 shell 工具 HTTP 调用本实例 API 时，
 * 无法携带浏览器登录态——注入 {@code HIMATE_AGENT_TOKEN} 环境变量 + {@code X-Agent-Token}
 * 头即可通过 AuthFilter（仅限回环来源）。
 *
 * <p>为什么不复用登录 JWT：JWT 30 天过期、改密码即全体失效（token_version+1），
 * 未初始化密码前也不存在——任何一种情形都会让 agent 的自调用静默变 401。
 * 本凭证与登录态解耦：进程启动时用 {@link SecureRandom} 生成 64 hex，生命周期 = 进程
 * （重启换新，无长期泄露面），随 {@code SubprocessEnv.forShell} 注入子进程环境。
 *
 * <p>安全边界：仅对回环来源放行（{@link #isLoopback}，取 remoteAddr 原值，不信转发头），
 * 局域网模式下外部设备即使拿到 token 也进不来；比较用常量时间 {@link MessageDigest#isEqual}。
 */
@Service
public class AgentTokenService implements ApplicationListener<WebServerInitializedEvent> {

    private static final Logger log = LoggerFactory.getLogger(AgentTokenService.class);

    /** agent 回环凭证请求头。 */
    public static final String TOKEN_HEADER = "X-Agent-Token";
    /** 子进程环境变量名：凭证本体。 */
    public static final String ENV_TOKEN = "HIMATE_AGENT_TOKEN";
    /** 子进程环境变量名：本实例 base URL（端口运行时探测，桌面版会顺延）。 */
    public static final String ENV_BASE_URL = "HIMATE_BASE_URL";

    private static final String[] LOOPBACK_ADDRESSES = {"127.0.0.1", "::1", "0:0:0:0:0:0:0:1"};

    private final String token = newToken();
    /** WebServerInitializedEvent 记录的实际监听端口（-1 = 尚未初始化）。 */
    private volatile int port = -1;

    /** 凭证本体（进程生命周期内稳定）。 */
    public String token() {
        return token;
    }

    /** 本实例 base URL（端口未知时返回空串，调用方按需降级）。 */
    public String baseUrl() {
        int p = port;
        return p > 0 ? "http://127.0.0.1:" + p : "";
    }

    /** AuthFilter 调用：回环来源 + 头内凭证与实例凭证一致才放行。 */
    public boolean matches(String remoteAddr, String headerToken) {
        return isLoopback(remoteAddr) && constantEquals(token, headerToken);
    }

    /** 回环来源判定：remoteAddr 原值比对（IPv4 + IPv6 双形态），不信任何转发头。 */
    static boolean isLoopback(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return false;
        }
        for (String addr : LOOPBACK_ADDRESSES) {
            if (addr.equals(remoteAddr)) {
                return true;
            }
        }
        return false;
    }

    /** 常量时间比较：防时序侧信道；任一为 null/空直接不等。 */
    static boolean constantEquals(String expected, String actual) {
        if (expected == null || actual == null || actual.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }

    /** 64 hex 随机凭证（32 字节，SecureRandom）。 */
    private static String newToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /** 运行时端口感知：桌面版从 18089 起顺延探测，写死端口会指向错误实例。 */
    @Override
    public void onApplicationEvent(WebServerInitializedEvent event) {
        int p = event.getWebServer().getPort();
        this.port = p;
        log.info("Agent 回环凭证就绪: baseUrl=http://127.0.0.1:{}（经环境变量 {} 注入 shell 子进程）", p, ENV_TOKEN);
    }

    /** 测试专用：直接绑定端口（不走 WebServer 事件）。 */
    public void bindPort(int p) {
        this.port = p;
    }
}
