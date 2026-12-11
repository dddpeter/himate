package top.dddpeter.himate.config;

import org.springframework.core.io.Resource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.ResourceResolver;
import org.springframework.web.servlet.resource.ResourceResolverChain;
import top.dddpeter.himate.tools.StoragePathService;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.file.Path;
import java.util.List;

/**
 * Web MVC 配置：静态资源映射。
 *
 * <p>将本地文件存储目录（{@code storage.local-path}）映射到 {@code /files/**}，
 * 使 {@link top.dddpeter.himate.media.MediaStorageService} 下载到本地的图片、
 * 音频等资源可通过 HTTP 直接访问。媒体 provider 生成结果本地化后返回 {@code /files/<name>}。
 *
 * <p>动态解析（2026-12-11 设置页热切）：/files/** 的根目录每次请求现场取
 * {@link StoragePathService#root()}——存储根热切后旧 URL 立即指向新根下的同名文件
 * （迁移流程会把旧文件整树拷入新根）。目录穿越防护：requestPath 规范化后必须落在
 * 当前根内，越界一律 404。
 */
@org.springframework.context.annotation.Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final StoragePathService storagePaths;

    public WebMvcConfig(StoragePathService storagePaths) {
        this.storagePaths = storagePaths;
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/files/**")
                .resourceChain(true)
                .addResolver(new DynamicStorageResolver());
    }

    /** 每次请求现场取当前存储根解析；带目录穿越校验。 */
    private class DynamicStorageResolver implements ResourceResolver {

        @Override
        public Resource resolveResource(HttpServletRequest request, String requestPath,
                                        List<? extends Resource> locations, ResourceResolverChain chain) {
            if (requestPath == null || requestPath.isBlank()) {
                return null;
            }
            Path root = storagePaths.root();
            Path target = root.resolve(requestPath).normalize();
            if (!target.startsWith(root) || !target.toFile().isFile()) {
                return null; // 越界或非文件 → 404
            }
            return new FileSystemResource(target.toFile());
        }

        @Override
        public String resolveUrlPath(String resourcePath,
                                     List<? extends Resource> locations, ResourceResolverChain chain) {
            return resourcePath == null || resourcePath.isBlank() ? null : resourcePath;
        }
    }
}
