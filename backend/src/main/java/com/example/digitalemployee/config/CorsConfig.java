package com.example.digitalemployee.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * CORS 配置：允许前端 (Vite dev server, default 5173) 跨域访问后端。
 */
@Configuration
public class CorsConfig implements WebMvcConfigurer {

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        // API 接口 — 限定允许的来源（dev + 生产域名），不与 allowedCredentials=true 同时用 "*"
        registry.addMapping("/api/**")
                .allowedOriginPatterns(
                        "http://localhost:*",
                        "http://127.0.0.1:*",
                        "https://*.e-hqins.com"
                )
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
