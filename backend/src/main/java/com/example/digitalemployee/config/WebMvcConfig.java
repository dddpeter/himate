package com.example.digitalemployee.config;

import com.example.digitalemployee.tools.FileStorageService;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web MVC 配置：静态资源映射。
 *
 * <p>将本地文件存储目录（{@code storage.local-path}）映射到 {@code /files/**}，
 * 使 {@link com.example.digitalemployee.media.MediaStorageService} 下载到本地的图片、
 * 音频等资源可通过 HTTP 直接访问。媒体 provider 生成结果本地化后返回 {@code /files/<name>}。
 */
@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final FileStorageService fileStorageService;

    public WebMvcConfig(FileStorageService fileStorageService) {
        this.fileStorageService = fileStorageService;
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        String root = fileStorageService.getRootPath();
        // file: 协议需以斜杠结尾，使相对文件名能正确解析
        String location = root.endsWith("/") ? "file:" + root : "file:" + root + "/";
        registry.addResourceHandler("/files/**")
                .addResourceLocations(location);
    }
}
