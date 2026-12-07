package top.dddpeter.himate.config;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 请求来源与认证属性工具（PLAN-AUTH）。
 *
 * <p>认证状态统一放 request attribute，Controller 层读取时不重复解析 token；
 * 来源 IP 直接读 {@code getRemoteAddr()}（内核栈保证，不信任何转发头——
 * 与 LocalOnlyFilter 同源逻辑，防伪造 loopback/内网来源）。
 */
public final class RequestSource {

    /** AuthFilter 写入：当前请求是否已通过 token 认证。 */
    public static final String ATTR_AUTHENTICATED = "himate.authenticated";

    private RequestSource() {
    }

    /** 客户端来源 IP（remoteAddr 原样；无请求上下文返回 unknown）。 */
    public static String remoteOf(HttpServletRequest req) {
        if (req == null) {
            return "unknown";
        }
        String remote = req.getRemoteAddr();
        return remote == null || remote.isBlank() ? "unknown" : remote;
    }
}
