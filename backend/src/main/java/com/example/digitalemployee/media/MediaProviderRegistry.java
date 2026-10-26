package com.example.digitalemployee.media;

import com.example.digitalemployee.config.MediaProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Provider 注册表与路由核心。
 *
 * <p>启动时收集所有 {@link MediaProvider} Bean，按能力分类索引。
 * {@link #generate(MediaRequest)} 按请求的能力选择 provider 并执行，
 * 选择策略：配置的 default-provider → 优先级（priority 升序）→ 注册顺序。
 *
 * <p>若启用了 {@code media.<capability>.download-to-local}，生成成功后由
 * {@link MediaStorageService} 把远端 URL 下载到本地，回填 {@link MediaResult#localPath()}。
 */
@Component
public class MediaProviderRegistry {

    private static final Logger log = LoggerFactory.getLogger(MediaProviderRegistry.class);

    private final MediaProperties properties;
    private final MediaStorageService storageService;
    /** 按能力索引的 provider 列表（已按 priority 排序）。 */
    private final Map<MediaCapability, List<MediaProvider>> capabilityIndex = new EnumMap<>(MediaCapability.class);

    public MediaProviderRegistry(List<MediaProvider> providers,
                                 MediaProperties properties,
                                 MediaStorageService storageService) {
        this.properties = properties;
        this.storageService = storageService;

        // 按能力分组（跳过零能力 provider，如未配置 api-key 的实例）
        for (MediaProvider p : providers) {
            if (p.capabilities().isEmpty()) {
                log.info("provider [{}] 无可用能力（凭证未配置或禁用），跳过注册", p.name());
                continue;
            }
            for (MediaCapability c : p.capabilities()) {
                capabilityIndex.computeIfAbsent(c, k -> new ArrayList<>()).add(p);
            }
        }
        // 每个能力内按 priority 升序（稳定排序，同 priority 保持注册顺序）
        Comparator<MediaProvider> byPriority = Comparator.comparingInt(this::priorityOf);
        for (List<MediaProvider> list : capabilityIndex.values()) {
            list.sort(byPriority);
        }

        if (providers.isEmpty()) {
            log.warn("MediaProviderRegistry: 无已注册的媒体 provider，媒体生成功能不可用");
        } else {
            log.info("MediaProviderRegistry: 已注册 {} 个 provider:", providers.size());
            for (MediaProvider p : providers) {
                log.info("  - {} 能力={} priority={}", p.name(), p.capabilities(), priorityOf(p));
            }
            log.info("  画图默认 provider: [{}] 语音默认: [{}] PPT默认: [{}]",
                    properties.getImage().getDefaultProvider(),
                    properties.getAudio().getDefaultProvider(),
                    properties.getPpt().getDefaultProvider());
        }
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
                    "没有可用的 " + cap + " provider，请在 application.yml 配置 media.providers.*");
        }
        MediaProvider provider = selected.get();
        log.debug("路由 {} → provider {}", cap, provider.name());

        MediaResult result = provider.generate(request);
        if (!result.success()) {
            return result;
        }

        // 图片能力默认开启本地化；其它能力暂不本地化（可按需扩展）
        if (cap == MediaCapability.IMAGE && properties.getImage().isDownloadToLocal()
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

    /** 按能力查找 provider：default-provider → priority → 注册顺序。 */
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
            log.warn("配置的 {} default-provider={} 未注册或无该能力，改用优先级选择",
                    cap, def);
        }
        // 2. priority 升序的首个（已在构造时排序）
        return Optional.of(list.get(0));
    }

    /** 读取某能力的 default-provider 配置。 */
    private String defaultProviderOf(MediaCapability cap) {
        return switch (cap) {
            case IMAGE -> properties.getImage().getDefaultProvider();
            case TTS -> properties.getAudio().getDefaultProvider();
            case PPT -> properties.getPpt().getDefaultProvider();
        };
    }

    /** 读取 provider 的 priority 配置，缺失返回大数（排序靠后）。 */
    private int priorityOf(MediaProvider p) {
        return properties.provider(p.name()).getPriority();
    }
}
