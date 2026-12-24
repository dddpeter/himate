package top.dddpeter.himate.config;

import org.springframework.core.io.Resource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.resource.ResourceResolver;
import org.springframework.web.servlet.resource.ResourceResolverChain;
import top.dddpeter.himate.tools.StoragePathService;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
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
 *
 * <p><b>响应头硬约束（2026-12-23 审计 P1）</b>：{@code /files/**} 不在 {@code /api/} 下，
 * 被 {@code AuthFilter} 判为免鉴权，且渠道入站附件（{@link top.dddpeter.himate.channel.AttachmentMime}）
 * 会放行 {@code .html} 落盘——直接访问即形成<b>同源</b>的 {@code text/html} 执行面，
 * 可读走 {@code localStorage} 里的 JWT。故该路径一律强制
 * {@code X-Content-Type-Options: nosniff}（禁 MIME 嗅探）+
 * {@code Content-Security-Policy: sandbox}（文档落入不透明源，脚本整体禁用）。
 * 两者对 {@code <img>}/{@code <audio>} 子资源加载无影响。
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

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new StaticServeHeaderInterceptor()).addPathPatterns("/files/**");
    }

    /** 给 {@code /files/**} 的响应补安全头（见类注释的硬约束说明）。 */
    static class StaticServeHeaderInterceptor implements HandlerInterceptor {

        @Override
        public boolean preHandle(HttpServletRequest request, jakarta.servlet.http.HttpServletResponse response,
                                 Object handler) {
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Content-Security-Policy", "sandbox");
            return true;
        }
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
            if (!target.toFile().isFile()) {
                return null; // 越界或非文件 → 404
            }
            // 真实路径比对：存储根内可能被放入指向外部的符号链接（如经 shell 工具创建），
            // 词法 normalize 防不住，必须 toRealPath 后再比对（对齐 FileTools.realOf，2026-12-11 评审 P2-1）
            try {
                Path realTarget = target.toRealPath();
                if (!realTarget.startsWith(root.toRealPath())) {
                    return null; // 链接解析后越界 → 404
                }
                return new FileSystemResource(realTarget.toFile());
            } catch (IOException e) {
                return null; // 链接解析失败（悬空等）→ 404
            }
        }

        @Override
        public String resolveUrlPath(String resourcePath,
                                     List<? extends Resource> locations, ResourceResolverChain chain) {
            return resourcePath == null || resourcePath.isBlank() ? null : resourcePath;
        }
    }
}
