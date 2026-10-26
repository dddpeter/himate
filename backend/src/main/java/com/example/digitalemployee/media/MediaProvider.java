package com.example.digitalemployee.media;

import java.util.Set;

/**
 * 媒体生成 Provider 抽象。
 *
 * <p>新增一个厂商（画图/TTS/PPT）只需实现本接口并声明能力，由 {@link MediaProviderRegistry}
 * 按能力路由。实现类应作为 Spring Bean 注册，配置激活由各 provider 自行读取
 * （推荐 {@code @ConditionalOnProperty} 或在构造时判断 enabled）。
 *
 * <p><b>实现约定</b>：
 * <ul>
 *   <li>{@link #generate} 应捕获自身异常，失败时返回 {@link MediaResult#error}，
 *       不向调用方抛异常（避免打断编排主流程）。</li>
 *   <li>{@link #name} 返回的唯一标识用于配置选择（{@code media.*.default-provider}）。</li>
 * </ul>
 */
public interface MediaProvider {

    /** Provider 唯一标识（小写英文，如 {@code "sensenova"}、{@code "dall-e"}）。 */
    String name();

    /** 该 provider 支持的能力集合（如 {@code Set.of(IMAGE)}）。 */
    Set<MediaCapability> capabilities();

    /**
     * 执行生成。
     *
     * @param request 请求（capability 必须属于 {@link #capabilities}）
     * @return 生成结果（成功/失败均通过返回值表达）
     */
    MediaResult generate(MediaRequest request);
}
