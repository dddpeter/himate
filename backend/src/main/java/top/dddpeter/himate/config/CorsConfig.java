package top.dddpeter.himate.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.ArrayList;
import java.util.List;

/**
 * CORS 配置：默认只允许本机前端（Vite dev server 5173 / 本机静态资源）跨域访问。
 *
 * <p>管理端点没有用户体系，凭证型 CORS（{@code allowCredentials=true}）的范围必须收紧：
 * 曾经放开的 {@code https://*.e-hqins.com} 通配子域一旦被注入页面利用，就能直接驱动本机管理 API。
 * 生产环境前端与后端同源（由 jar 内置静态资源提供），本来也不需要 CORS。
 *
 * <p>确需外部前端时，用 {@code himate.cors.extra-origins}（逗号分隔，支持通配符）显式放开，
 * 并且同步开启服务端鉴权，不要依赖 CORS 当安全边界。
 */
@Configuration
public class CorsConfig implements WebMvcConfigurer {

    @Value("${himate.cors.extra-origins:}")
    private String extraOrigins;

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        List<String> origins = new ArrayList<>(List.of(
                "http://localhost:*",
                "http://127.0.0.1:*"
        ));
        if (extraOrigins != null && !extraOrigins.isBlank()) {
            for (String item : extraOrigins.split(",")) {
                if (!item.isBlank()) {
                    origins.add(item.trim());
                }
            }
        }
        // API 接口 — 限定允许的来源（dev 本机 + 显式配置），不与 allowedCredentials=true 同时用 "*"
        registry.addMapping("/api/**")
                .allowedOriginPatterns(origins.toArray(String[]::new))
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .allowCredentials(true)
                .maxAge(3600);
        // 本地化媒体资源（图片/音频），前端 <img>/<audio> 跨域访问需要
        registry.addMapping("/files/**")
                .allowedOriginPatterns("*")
                .allowedMethods("GET")
                .maxAge(3600);
    }
}
