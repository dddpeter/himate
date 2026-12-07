package top.dddpeter.himate.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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
import java.util.function.BooleanSupplier;

/**
 * 管理端点本机访问过滤：默认仅放行回环地址，杜绝局域网其他设备直接调用管理 API。
 *
 * <p>开关动态读 {@link NetworkSettings#localOnly()}（设置 → 运行环境「服务监听」）：
 * {@code himate.api.local-only} env/yml 只作首次默认值。切到局域网模式后本过滤放行
 * 外部来源，配合 {@code server.address=0.0.0.0}（重启生效）对局域网开放——当前无
 * 服务端鉴权，局域网内任何设备可调用全部接口（含本地命令/文件/模型配置），
 * 只应在可信网络开启。
 */
@Component
@Order(1)
public class LocalOnlyFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(LocalOnlyFilter.class);

    /** 动态开关（NetworkSettings 方法引用；包内构造便于单测注入）。 */
    private final BooleanSupplier localOnly;

    // 双构造器（单测走包内 BooleanSupplier 版）必须显式标注装配入口，
    // 否则 Spring 回退无参构造直接启动失败（0.2.5 首启崩 · No default constructor found）
    @Autowired
    public LocalOnlyFilter(NetworkSettings networkSettings) {
        this(networkSettings::localOnly);
    }

    LocalOnlyFilter(BooleanSupplier localOnly) {
        this.localOnly = localOnly;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (localOnly.getAsBoolean() && request instanceof HttpServletRequest req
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

    public static boolean isLoopback(String addr) {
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
