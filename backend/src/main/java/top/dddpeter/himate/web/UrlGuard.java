package top.dddpeter.himate.web;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

/**
 * 出网 URL 安全校验（SSRF 防护，PLAN-WEB-TOOLS）。
 *
 * <p>威胁模型：模型输出的 URL 可能指向本机/内网服务（管理端口、内网后台、
 * 云元数据 169.254.169.254 等），web_fetch 若直接抓取会把响应内容回灌给模型，
 * 造成内网信息泄露。本类在每次请求前（含重定向的每一跳）校验目标 host
 * 解析出的<b>全部</b> IP 均为公网地址，任一不合规即整条拒绝。
 *
 * <p>已知窗口：校验解析与 HttpClient 实际连接各做一次 DNS 解析，两次之间理论上
 * 存在 DNS rebinding 窗口；个人 agent 本机部署场景下与 ShellGuard 同一定位——
 * 辅助拦截，不是硬安全边界。
 *
 * <p>参考：agents-flex WebFetchTool 的内网拦截在源码中被注释掉（docs/zh/chat/webfetch.md
 * 明确警告），本类即补上该缺失。
 */
public class UrlGuard {

    /** 是否放行回环地址：生产恒 false；单测用本地 HttpServer 走全链路时置 true。 */
    private final boolean allowLoopback;

    public UrlGuard() {
        this(false);
    }

    public UrlGuard(boolean allowLoopback) {
        this.allowLoopback = allowLoopback;
    }

    /**
     * 校验 URL 并返回归一化 URI；不合法抛 {@link IllegalArgumentException}（中文原因，可直接回给模型）。
     */
    public URI check(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("URL 不能为空");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (Exception e) {
            throw new IllegalArgumentException("URL 格式不合法：" + rawUrl);
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("仅支持 http/https 网址，当前协议：" + scheme);
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("URL 缺少主机名：" + rawUrl);
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("URL 不允许携带用户名密码");
        }
        try {
            for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
                if (!isPublic(address) && !(allowLoopback && address.isLoopbackAddress())) {
                    throw new IllegalArgumentException(
                            "目标地址属于内网/保留地址，已拦截：" + uri.getHost() + " → " + address.getHostAddress());
                }
            }
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("域名解析失败：" + uri.getHost());
        }
        return uri;
    }

    /**
     * 是否公网地址（严格定义，纯函数便于单测）：
     * 拒回环、任意本地（0.0.0.0/::）、链路本地（169.254/16 与 fe80::/10）、
     * 站点本地（10/8、172.16/12、192.168/16）、组播、IPv6 unique-local（fc00::/7）、
     * CGNAT（100.64/10）与基准测试段（198.18/15）。
     */
    public static boolean isPublic(InetAddress address) {
        if (address.isLoopbackAddress() || address.isAnyLocalAddress()
                || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return false;
        }
        byte[] b = address.getAddress();
        if (b.length == 16) {
            return (b[0] & 0xfe) != 0xfc;   // IPv6 unique-local fc00::/7
        }
        if (b.length == 4) {
            int i0 = b[0] & 0xff;
            int i1 = b[1] & 0xff;
            if (i0 == 100 && i1 >= 64 && i1 <= 127) {
                return false;   // CGNAT 100.64/10
            }
            if (i0 == 198 && i1 >= 18 && i1 <= 19) {
                return false;   // 基准测试段 198.18/15
            }
        }
        return true;
    }
}
