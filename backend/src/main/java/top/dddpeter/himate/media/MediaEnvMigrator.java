package top.dddpeter.himate.media;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.config.MediaProperties;
import top.dddpeter.himate.db.MediaProviderStore;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.media.provider.SenseNovaImageProvider;

import java.util.HashMap;
import java.util.Map;

/**
 * 媒体 env/yml 首启迁移（PLAN-MEDIA-UI R1，照 AiConfig 模式）：
 * 把 yml {@code media.providers.sensenova} + env {@code SENSENOVA_*} 首次导入
 * {@code media_providers} 表，标记 {@code media_env_migrated} 置位后 env 不再生效。
 *
 * <p>幂等：标记已置 → 完全跳过。旧升级路径（表里无标记）→ 首次启动自动把现役
 * sensenova 配置入库（id = {@code sensenova}），行为无缝。
 */
@Component
public class MediaEnvMigrator {

    private static final Logger log = LoggerFactory.getLogger(MediaEnvMigrator.class);

    /** 一次性迁移标记。 */
    public static final String MIGRATED_FLAG_KEY = "media_env_migrated";
    /** 迁移产物实例 id（与旧 default-provider 名一致，兼容历史指向）。 */
    public static final String LEGACY_SENSENOVA_ID = "sensenova";

    private final MediaProviderStore store;
    private final SessionMetaStore metaStore;
    private final MediaProperties properties;

    private java.util.function.Function<String, String> envLookup = System::getenv;

    @Autowired  // 两个构造器并存时 Spring 不会自动选择，必须显式标注装配入口
    public MediaEnvMigrator(MediaProviderStore store,
                            SessionMetaStore metaStore,
                            MediaProperties properties) {
        this.store = store;
        this.metaStore = metaStore;
        this.properties = properties;
        migrate();
    }

    /** 测试注入 env lookup（评审 S4）：本机 shell API key 环境变量不再污染测试结果。 */
    public MediaEnvMigrator(MediaProviderStore store,
                            SessionMetaStore metaStore,
                            MediaProperties properties,
                            java.util.function.Function<String, String> envLookup) {
        this.store = store;
        this.metaStore = metaStore;
        this.properties = properties;
        this.envLookup = envLookup;
        migrate();
    }

    /** 启动期一次性导入（幂等）。 */
    private void migrate() {
        if ("true".equals(metaStore.getConfig(MIGRATED_FLAG_KEY))) {
            log.info("媒体 env 迁移标记已置，跳过（DB 为唯一事实源）");
            return;
        }
        try {
            MediaProperties.Provider cfg = properties.provider("sensenova");
            // yml 占位符已展开 env（${SENSENOVA_API_KEY:}）；env 显式覆盖兜底（yml 缺占位符的部署形态）
            String apiKey = cfg.getApiKey();
            if (apiKey == null || apiKey.isBlank()) {
                String envKey = envLookup.apply("SENSENOVA_API_KEY");
                if (envKey != null && !envKey.isBlank()) {
                    apiKey = envKey;
                }
            }
            String endpoint = cfg.getEndpoint();
            if (endpoint == null || endpoint.isBlank()) {
                String envEndpoint = envLookup.apply("SENSENOVA_BASE_URL");
                endpoint = envEndpoint == null || envEndpoint.isBlank()
                        ? "https://token.sensenova.cn/v1/images/generations" : envEndpoint;
            }
            boolean hasConfig = (apiKey != null && !apiKey.isBlank())
                    || envLookup.apply("SENSENOVA_API_KEY") != null;
            if (hasConfig) {
                Map<String, String> params = new HashMap<>(cfg.getParams());
                long now = System.currentTimeMillis();
                store.upsert(new MediaProviderEntity(
                        LEGACY_SENSENOVA_ID,
                        SenseNovaImageProvider.TYPE,
                        "SenseNova（env 迁移）",
                        cfg.isEnabled(),
                        cfg.getPriority(),
                        endpoint,
                        apiKey,
                        cfg.getModel() == null || cfg.getModel().isBlank() ? "sensenova-u1-fast" : cfg.getModel(),
                        params,
                        now,
                        now));
                log.info("已导入 yml/env SenseNova 媒体实例: id={}, model={}, apiKey={}",
                        LEGACY_SENSENOVA_ID, cfg.getModel(), apiKey == null || apiKey.isBlank() ? "未配置" : "已配置");
            } else {
                log.info("yml/env 无 SenseNova 媒体配置，跳过导入（仅置迁移标记）");
            }
            metaStore.putConfig(MIGRATED_FLAG_KEY, "true");
        } catch (RuntimeException e) {
            // 迁移失败不置标记（下次启动重试），也不阻断启动
            log.warn("媒体 env 迁移失败（下次启动重试）: {}", e.getMessage());
        }
    }
}
