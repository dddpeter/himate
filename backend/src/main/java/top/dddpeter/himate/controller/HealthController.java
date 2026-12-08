package top.dddpeter.himate.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 免认证存活探测端点（AuthFilter 白名单成员）。
 *
 * <p>外部监控/探活脚本约定俗成打 {@code /api/health}，该路径不在登录体系内、
 * 也不在 {@code /api/v1/himate} 前缀下，故独立成控制器；仅回显存活状态，
 * 无任何敏感数据（深度自检 {@code /api/v1/himate/health/deep} 仍需 token）。
 * 来源限制仍由 {@code LocalOnlyFilter}（@Order(1)）先行，默认仅本机可达。
 */
@RestController
@RequestMapping("/api")
public class HealthController {

    /** 存活探测：能返回 200 即代表 Web 容器已监听、应用可用。 */
    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of(
                "status", "UP",
                "service", "himate",
                "timestamp", System.currentTimeMillis());
    }
}
