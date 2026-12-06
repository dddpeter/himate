package top.dddpeter.himate.media;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.MediaProviderStore;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Provider 注册表与路由核心（PLAN-MEDIA-UI R1 多实例改造）。
 *
 * <p>索引来源两路：{@code media_providers} 表（工厂按 type 构建，可界面增删改查）
 * + 本地静态 Bean（如 local-ppt，无外部依赖）。{@link #reload()} 整表替换 volatile 索引
 * （照 WebFetchSettings 运行时生效模式），请求线程无锁读——保存/启停/删除后调用。
 *
 * <p>{@link #generate(MediaRequest)} 按能力选择 provider：配置的 default-provider
 * （{@link MediaSettings}，即时生效）→ priority 升序 → 注册顺序。
 */
@Component
public class MediaProviderRegistry {

    private static final Logger log = LoggerFactory.getLogger(MediaProviderRegistry.class);

    private final MediaProviderStore store;
    private final List<MediaProviderFactory> factories;
    /** 本地静态实现（如 local-ppt）：无实例行，始终在册。 */
    private final List<MediaProvider> staticProviders;
    private final MediaSettings settings;
    private final MediaStorageService storageService;

    /** 按能力索引的 provider 列表（已按 priority 排序）。volatile 整表替换：reload 线程写、请求线程读。 */
    private volatile Map<MediaCapability, List<MediaProvider>> capabilityIndex = Map.of();
    /** 全部在册 provider（测试/展示用），volatile 同上。 */
    private volatile List<MediaProvider> allProviders = List.of();

    public MediaProviderRegistry(MediaProviderStore store,
                                 List<MediaProviderFactory> factories,
                                 List<MediaProvider> staticProviders,
                                 MediaSettings settings,
                                 MediaStorageService storageService,
                                 MediaEnvMigrator envMigrator) {
        this.store = store;
        this.factories = List.copyOf(factories);
        this.staticProviders = List.copyOf(staticProviders);
        this.settings = settings;
        this.storageService = storageService;
        // 构造参数依赖 envMigrator：迁移先于首建索引（老用户首启把 yml/env 配置导入表后才建索引）
        reload();
    }

    /** 重建索引：表加载 + 工厂构建 + 静态 Bean 合并。保存/启停/删除后调用，对所有会话即时生效。 */
    public synchronized void reload() {
        Map<MediaCapability, List<MediaProvider>> index = new EnumMap<>(MediaCapability.class);
        List<MediaProvider> all = new ArrayList<>();

        // 1. DB 实例（工厂按 type 构建）
        List<MediaProviderEntity> entities = store.list();
        for (MediaProviderEntity entity : entities) {
            MediaProviderFactory factory = factories.stream()
                    .filter(f -> f.type().equalsIgnoreCase(entity.type()))
                    .findFirst()
                    .orElse(null);
            if (factory == null) {
                log.warn("媒体实例 [{}] type={} 无对应工厂，跳过（检查实现类是否注册）", entity.id(), entity.type());
                continue;
            }
            MediaProvider p = factory.create(entity);
            if (p.capabilities().isEmpty()) {
                log.info("媒体实例 [{}] 无可用能力（禁用或凭证未配置），跳过注册", entity.id());
                continue;
            }
            all.add(p);
            for (MediaCapability c : p.capabilities()) {
                index.computeIfAbsent(c, k -> new ArrayList<>()).add(p);
            }
        }

        // 2. 本地静态实现（无实例行，如 local-ppt）
        for (MediaProvider p : staticProviders) {
            if (all.stream().anyMatch(x -> x.name().equalsIgnoreCase(p.name()))) {
                continue; // 同名去重（防御：理论上不会发生）
            }
            all.add(p);
            for (MediaCapability c : p.capabilities()) {
                index.computeIfAbsent(c, k -> new ArrayList<>()).add(p);
            }
        }

        // 每个能力内按 priority 升序（稳定排序，同优先级保持加载顺序）
        Comparator<MediaProvider> byPriority = Comparator.comparingInt(MediaProvider::priority);
        for (List<MediaProvider> list : index.values()) {
            list.sort(byPriority);
        }

        // 整表替换（volatile 写），请求线程下次读取即新索引
        this.capabilityIndex = Map.copyOf(index);
        this.allProviders = List.copyOf(all);

        if (all.isEmpty()) {
            log.warn("MediaProviderRegistry: 无已注册的媒体 provider，媒体生成功能不可用（设置 → 媒体可配置）");
        } else {
            log.info("MediaProviderRegistry: 已注册 {} 个 provider:", all.size());
            for (MediaProvider p : all) {
                log.info("  - {} (type={}) 能力={} priority={}", p.name(), p.type(), p.capabilities(), p.priority());
            }
            log.info("  画图默认 provider: [{}]", settings.imageDefaultProvider());
        }
    }

    /** 全部在册 provider（界面展示/在线测试按 id 查找用）。 */
    public List<MediaProvider> providers() {
        return allProviders;
    }

    /** 按实例 id 查找在册 provider；不在册（禁用/无能力/不存在）返回 empty。 */
    public Optional<MediaProvider> byId(String id) {
        return allProviders.stream().filter(p -> p.name().equalsIgnoreCase(id)).findFirst();
    }

    /**
     * 执行媒体生成：按能力选 provider → 生成 → （可选）本地化。
     *
     * @return 生成结果；无可用 provider 时返回失败结果（不抛异常）
     */
    public MediaResult generate(MediaRequest request) {
        MediaCapability cap = request.capability();
        Optional<MediaProvider> selected = selectProvider(cap);
        if (selected.isEmpty()) {
            return MediaResult.error("none",
                    "没有可用的 " + cap + " provider，请在「设置 → 媒体」配置实例");
        }
        MediaProvider provider = selected.get();
        log.debug("路由 {} → provider {}", cap, provider.name());

        MediaResult result = provider.generate(request);
        if (!result.success()) {
            return result;
        }

        // 图片能力默认开启本地化；其它能力暂不本地化（可按需扩展）
        if (cap == MediaCapability.IMAGE && settings.downloadToLocal()
                && result.remoteUrl() != null && result.localPath() == null) {
            String local = storageService.downloadToLocal(
                    result.remoteUrl(), MediaStorageService.guessExtension(result.remoteUrl()));
            if (local != null) {
                result = new MediaResult(true, result.remoteUrl(), local,
                        result.mediaType(), result.providerName(), null);
            }
        }
        return result;
    }

    /** 按能力查找 provider：default-provider（MediaSettings，即时生效）→ priority → 注册顺序。 */
    private Optional<MediaProvider> selectProvider(MediaCapability cap) {
        List<MediaProvider> list = capabilityIndex.get(cap);
        if (list == null || list.isEmpty()) {
            return Optional.empty();
        }
        // 1. 配置的 default-provider（若指定且存在）
        String def = defaultProviderOf(cap);
        if (def != null && !def.isBlank()) {
            Optional<MediaProvider> matched = list.stream()
                    .filter(p -> p.name().equalsIgnoreCase(def))
                    .findFirst();
            if (matched.isPresent()) {
                return matched;
            }
            log.warn("配置的 {} default-provider={} 未注册或无该能力，改用优先级选择", cap, def);
        }
        // 2. priority 升序的首个（reload 时已排序）
        return Optional.of(list.get(0));
    }

    /** 读取某能力的 default-provider（当前仅 IMAGE 走界面配置；TTS/PPT 暂无实例化配置，空 = 按 priority）。 */
    private String defaultProviderOf(MediaCapability cap) {
        return switch (cap) {
            case IMAGE -> settings.imageDefaultProvider();
            case TTS -> "";
            case PPT -> "";
        };
    }
}
