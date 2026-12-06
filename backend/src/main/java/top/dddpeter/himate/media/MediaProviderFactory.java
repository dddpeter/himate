package top.dddpeter.himate.media;

/**
 * 媒体 provider 工厂（PLAN-MEDIA-UI R1）：按厂商类型把 DB 实例配置构建为运行时 provider。
 *
 * <p>Registry reload 时对 {@code media_providers} 表的每一行按 {@code type} 找到对应工厂，
 * 调 {@link #create} 产出实例。新增厂商 = 实现本工厂 + 一个 {@link MediaProvider} 实现类，
 * 前端 type 下拉预留扩展位（dall-e/wanx），无需改 Registry 与调用链。
 */
public interface MediaProviderFactory {

    /** 本工厂负责的厂商类型（如 {@code "sensenova"}），与表 {@code media_providers.type} 对应。 */
    String type();

    /** 由实例配置构建 provider（无凭证/禁用也照常构建，能力注册由 provider 自判）。 */
    MediaProvider create(MediaProviderEntity entity);
}
