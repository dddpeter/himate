package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import top.dddpeter.himate.auth.AuthService;
import top.dddpeter.himate.config.RequestSource;

import jakarta.servlet.http.HttpServletRequest;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 登录授权端点（PLAN-AUTH）：设置密码 / 登录签发 token / 改密码 / 状态查询。
 *
 * <p>全部在 AuthFilter 豁免名单内（/auth/** 不鉴权，否则死锁）；
 * setup 仅未初始化时可用，局域网未初始化设备不提供本端口的可用入口
 * （登录页只给引导文案，见 PLAN-AUTH §4）。
 */
@RestController
@RequestMapping("/api/v1/himate/auth")
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    /** 状态：是否已初始化 + 当前请求是否已认证（登录页/设置页分流用）。 */
    @GetMapping("/status")
    public Map<String, Object> status(jakarta.servlet.http.HttpServletRequest req) {
        Object authed = req.getAttribute(RequestSource.ATTR_AUTHENTICATED);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("initialized", authService.isInitialized());
        m.put("authenticated", Boolean.TRUE.equals(authed));
        return m;
    }

    /** 首次设置密码；已初始化 / 密码不合规返回 fail。仅允许本机发起——局域网模式下
     * 未初始化的存量升级窗口（旧库已绑 0.0.0.0 但 auth_credential 无记录）若不设防，
     * 局域网先到者可抢占设密码、接管含 shell/exec 的整个实例。 */
    @PostMapping("/setup")
    public Map<String, Object> setup(jakarta.servlet.http.HttpServletRequest req,
                                     @RequestBody Map<String, Object> body) {
        try {
            // 复用 LocalOnlyFilter.isLoopback（String addr → InetAddress 判定）
            if (!top.dddpeter.himate.config.LocalOnlyFilter.isLoopback(RequestSource.remoteOf(req))) {
                // 易用性：给出可执行的下一步（端口取实际监听值，桌面版可能顺延非 18089）
                return Map.of("ok", false, "error", "初始密码设置仅限本机操作——请在服务所在电脑的浏览器打开 http://localhost:"
                        + req.getLocalPort() + " 完成设置");
            }
        } catch (Exception e) {
            return Map.of("ok", false, "error", "无法识别请求来源，已拒绝设置");
        }
        String password = str(body, "password");
        var result = authService.setup(password);
        if (!result.ok()) {
            return Map.of("ok", false, "error", result.error());
        }
        return loginPayload(result);
    }

    /** 登录：密码正确签发 30 天 JWT。 */
    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        String password = str(body, "password");
        var result = authService.login(RequestSource.remoteOf(req), password);
        if (!result.ok()) {
            return Map.of("ok", false, "error", result.error());
        }
        return loginPayload(result);
    }

    /** 改密码：旧密码验证 + token_version+1（全部旧 token 立即失效）。 */
    @PutMapping("/password")
    public Map<String, Object> changePassword(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        // 改密码必须持有效 token（不在豁免语义内）；AuthFilter 已拦未认证请求，这里双保险
        if (!Boolean.TRUE.equals(req.getAttribute(RequestSource.ATTR_AUTHENTICATED))) {
            return Map.of("ok", false, "error", "未认证");
        }
        var result = authService.changePassword(str(body, "oldPassword"), str(body, "newPassword"));
        if (!result.ok()) {
            return Map.of("ok", false, "error", result.error());
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("tokenVersion", result.tokenVersion());
        m.put("message", "密码已修改，所有已登录设备需要重新登录");
        return m;
    }

    private Map<String, Object> loginPayload(AuthService.LoginResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("token", r.token());
        m.put("expiresInSeconds", r.expiresInSeconds());
        return m;
    }

    private static String str(Map<String, Object> body, String key) {
        Object v = body == null ? null : body.get(key);
        return v == null ? null : String.valueOf(v);
    }
}
