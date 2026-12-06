package top.dddpeter.himate.media;

import java.util.Set;

/**
 * 媒体生成 Provider 抽象。
 *
 * <p>新增一个厂商（画图/TTS/PPT）的接入方式（二选一）：
 * <ul>
 *   <li><b>可配置多实例</b>（需凭证/端点）：实现 {@link MediaProviderFactory} + 本接口，
 *       由 Registry 按 {@code media_providers} 表逐行构建，界面可增删改查。</li>
 *   <li><b>本地静态实现</b>（无外部依赖，如 local-ppt）：直接声明为 Spring Bean，
 *       Registry 启动/reload 时自动纳入。</li>
 * </ul>
 *
 * <p><b>实现约定</b>：
 * <ul>
 *   <li>{@link #generate} 应捕获自身异常，失败时返回 {@link MediaResult#error}，
 *       不向调用方抛异常（避免打断编排主流程）。</li>
 *   <li>{@link #name} 返回的标识用于默认 provider 选择（{@code media.image.default-provider}），
 *       多实例下为实例 id。</li>
 * </ul>
 */
public interface MediaProvider {

    /** Provider 唯一标识（多实例下语义为「实例 id」，如 {@code "sensenova-2"}）。 */
    String name();

    /**
     * 厂商类型（与 {@code media_providers.type} 对应）；本地静态 Bean 无实例行时回退 name。
     * 用于界面展示与默认 provider 匹配的辅助信息。
     */
    default String type() {
        return name();
    }

    /** 路由优先级（数字越小越优先）；本地静态 Bean 默认居中。 */
    default int priority() {
        return 100;
    }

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
