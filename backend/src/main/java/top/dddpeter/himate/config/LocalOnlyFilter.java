package top.dddpeter.himate.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;

/**
 * 管理端点本机访问过滤：默认仅放行回环地址，杜绝局域网其他设备直接调用管理 API。
 *
 * <p>仅在 {@code himate.api.local-only=true}（默认）时生效。若确需局域网访问，
 * 显式设置该属性为 false，并配合 {@code server.address} 绑定到预期网卡；
 * 这两处都放开之后请自行补服务端鉴权。
 */
@Component
@Order(1)
public class LocalOnlyFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(LocalOnlyFilter.class);

    private final boolean localOnly;

    public LocalOnlyFilter(@Value("${himate.api.local-only:true}") boolean localOnly) {
        this.localOnly = localOnly;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (localOnly && request instanceof HttpServletRequest req
                && response instanceof HttpServletResponse res) {
            String remote = req.getRemoteAddr();
            if (!isLoopback(remote)) {
                log.warn("拒绝非本机来源的管理请求: remote={} uri={}", remote, req.getRequestURI());
                res.sendError(HttpServletResponse.SC_FORBIDDEN);
                return;
            }
        }
        chain.doFilter(request, response);
    }

    static boolean isLoopback(String addr) {
        if (addr == null || addr.isBlank()) {
            return false;
        }
        try {
            return InetAddress.getByName(addr).isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }
}