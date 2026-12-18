package top.dddpeter.himate.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

import top.dddpeter.himate.a2a.A2aAuthenticator;
import top.dddpeter.himate.a2a.A2aIdentity;
import top.dddpeter.himate.auth.AgentTokenService;
import top.dddpeter.himate.auth.AuthService;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 接口鉴权过滤（PLAN-AUTH）：全来源强制 token（2026-12-07 拍板，本机不豁免）。
 *
 * <p>排在 {@link LocalOnlyFilter}（@Order(1)）之后：先做来源限制，再做身份校验。
 * 校验规则：{@code Authorization: Bearer <JWT>}，签名/过期/ver 三者全对才放行；
 * 失败统一 401 + JSON，前端据此跳登录页。
 *
 * <p>豁免白名单（不鉴权否则死锁或无法到达登录页）：
 * ① 非 /api/ 路径（SPA 静态资源，登录页本身的载体）；
 * ② /api/v1/himate/auth/**（登录体系自身）；
 * ③ /api/v1/himate/runtime/ready（Tauri 壳轮询端点，壳不参与鉴权）；
 * ④ /api/v1/himate/terminal/ws（终端 WS 握手，浏览器 WS API 无法带 header，
 *    鉴权由 TerminalWebSocketHandler 首条消息强制补位：未鉴权 5 秒即断、
 *    失败即关，且总闸默认关闭——豁免的只是 header 校验，不是不要鉴权）；
 * ⑤ /api/health（免认证存活探测：外部监控约定路径，只回显 status=UP 无敏感数据，
 *    LocalOnlyFilter 仍先行；深度自检 /api/v1/himate/health/deep 不在豁免之列）。
 * SSE 流式端点为 POST + fetch，标准 header 鉴权可用，不在豁免之列。
 *
 * <p>补充通道：agent 经 shell 工具 HTTP 自调本实例时无法携带浏览器登录态，
 * 凭 {@link AgentTokenService}（X-Agent-Token + 仅回环来源）放行——
 * 与登录态解耦，不受 JWT 过期/改密影响；局域网来源带凭证也拒。
 */
@Component
@Order(2)
public class AuthFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(AuthFilter.class);

    static final String READY_PATH = "/api/v1/himate/runtime/ready";
    static final String AUTH_PREFIX = "/api/v1/himate/auth/";
    /** 终端 WS 握手：浏览器 WS API 无法带 Authorization header，鉴权由 handler 首条消息补位（5 秒超时强断）。 */
    static final String TERMINAL_WS_PATH = "/api/v1/himate/terminal/ws";
    /** 免认证存活探测：外部监控/探活约定路径，仅回显存活状态（见 HealthController）。 */
    static final String HEALTH_PATH = "/api/health";
    /** A2A JSON-RPC 端点（PLAN-A2A）：不在 /api/ 前缀下，默认被非 /api/ 规则豁免——必须显式收回，否则无 token 可调。 */
    static final String A2A_PATH = "/a2a";
    /** A2A Agent Card：能力发现端点免鉴权（只暴露能力清单与端点地址，无敏感数据）。 */
    static final String AGENT_CARD_PATH = "/.well-known/agent-card.json";

    private final AuthService authService;
    private final AgentTokenService agentToken;
    private final A2aAuthenticator a2aAuth;

    public AuthFilter(AuthService authService, AgentTokenService agentToken, A2aAuthenticator a2aAuth) {
        this.authService = authService;
        this.agentToken = agentToken;
        this.a2aAuth = a2aAuth;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest req) || !(response instanceof HttpServletResponse res)) {
            chain.doFilter(request, response);
            return;
        }
        String uri = req.getRequestURI();
        String token = bearerOf(req.getHeader("Authorization"));
        if (isExempt(uri)) {
            // 豁免 = 不强制，但带有效 token 仍标真——/auth/status 要对已登录用户
            // 返回 authenticated=true，否则每次刷新都掉回登录页（diff 自审修）
            req.setAttribute(RequestSource.ATTR_AUTHENTICATED, authService.verifyToken(token));
            chain.doFilter(request, response);
            return;
        }
        boolean authenticated = authService.verifyToken(token)
                || agentToken.matches(RequestSource.remoteOf(req),
                        req.getHeader(AgentTokenService.TOKEN_HEADER));
        // PLAN-A2A-V1 #9：/a2a 额外接受 peer token（与登录 JWT 解耦）；命中写 identity 供归属/限流用
        if (!authenticated && A2A_PATH.equals(uri)) {
            A2aIdentity peer = a2aAuth.authenticate(token);
            if (peer != null) {
                authenticated = true;
                req.setAttribute(A2aIdentity.ATTR, peer);
            }
        }
        if (authenticated && A2A_PATH.equals(uri) && req.getAttribute(A2aIdentity.ATTR) == null) {
            req.setAttribute(A2aIdentity.ATTR, A2aIdentity.USER);
        }
        req.setAttribute(RequestSource.ATTR_AUTHENTICATED, authenticated);
        if (!authenticated) {
            log.info("拒绝未认证请求: remote={} uri={}", RequestSource.remoteOf(req), uri);
            res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            res.setContentType(MediaType.APPLICATION_JSON_VALUE);
            res.setCharacterEncoding(StandardCharsets.UTF_8.name());
            res.getWriter().write("{\"ok\":false,\"error\":\"unauthorized\"}");
            return;
        }
        chain.doFilter(request, response);
    }

    /** 白名单：SPA 静态资源 / 登录体系自身 / 壳轮询端点 / 终端 WS 握手 / 免认证存活探测。 */
    static boolean isExempt(String uri) {
        if (uri == null) {
            return true;
        }
        // A2A JSON-RPC 端点要 Bearer：它不在 /api/ 前缀下，默认会被下面的非 /api/ 规则放行，
        // 这里显式收回——Agent Card 仍免鉴权（发现端点只暴露能力清单）。
        if (A2A_PATH.equals(uri)) {
            return false;
        }
        return !uri.startsWith("/api/")
                || AGENT_CARD_PATH.equals(uri)
                || uri.startsWith(AUTH_PREFIX)
                || READY_PATH.equals(uri)
                || TERMINAL_WS_PATH.equals(uri)
                || HEALTH_PATH.equals(uri);
    }

    /** 解析 Bearer 头；格式不符返回 null。 */
    static String bearerOf(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        String trimmed = header.trim();
        return trimmed.regionMatches(true, 0, "Bearer ", 0, 7)
                ? trimmed.substring(7).trim()
                : null;
    }
}
