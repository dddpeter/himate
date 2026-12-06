package top.dddpeter.himate.media.provider;

import org.springframework.stereotype.Component;
import top.dddpeter.himate.media.MediaProvider;
import top.dddpeter.himate.media.MediaProviderEntity;
import top.dddpeter.himate.media.MediaProviderFactory;
import top.dddpeter.himate.tools.FileStorageService;

/**
 * SenseNova provider 工厂（PLAN-MEDIA-UI R1）：{@code media_providers.type = "sensenova"} 的实例构建器。
 *
 * <p>前端 type 下拉预留 dall-e/wanx 扩展位——新增厂商照本例补工厂 + 实现类即可。
 */
@Component
public class SenseNovaImageProviderFactory implements MediaProviderFactory {

    private final FileStorageService storage;

    public SenseNovaImageProviderFactory(FileStorageService storage) {
        this.storage = storage;
    }

    @Override
    public String type() {
        return SenseNovaImageProvider.TYPE;
    }

    @Override
    public MediaProvider create(MediaProviderEntity entity) {
        return new SenseNovaImageProvider(entity, storage);
    }
}
