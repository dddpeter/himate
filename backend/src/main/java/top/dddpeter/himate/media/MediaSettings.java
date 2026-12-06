package top.dddpeter.himate.media;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.SessionMetaStore;

/**
 * 媒体能力级设置（PLAN-MEDIA-UI R1）：设置 → 媒体 Tab 的开关与默认实例，存 SQLite
 * {@code app_config}，保存即时生效（Registry 每次请求读取，无需 reload/重启）。
 *
 * <p>env/yml（{@code media.image.*}）只作首次默认值——界面从未设置时兜底，与 NetworkSettings
 * 同一语义。实例级配置在 {@code media_providers} 表，本类只管能力级开关。
 */
@Component
public class MediaSettings {

    private static final Logger log = LoggerFactory.getLogger(MediaSettings.class);

    /** app_config：画图默认 provider 实例 id（空 = 按 priority）。 */
    public static final String KEY_IMAGE_DEFAULT = "media.image.default-provider";
    /** app_config：远端图片下载到本地持久化。 */
    public static final String KEY_DOWNLOAD_TO_LOCAL = "media.image.download-to-local";

    private final SessionMetaStore store;
    /** yml/env 首次默认值（界面从未设置时兜底）。 */
    private final String envDefaultProvider;
    private final boolean envDownloadToLocal;

    /** db 期望值；null = 界面从未设置。volatile：保存线程写、请求线程读。 */
    private volatile String imageDefaultProvider;
    /** db 期望值；null = 界面从未设置。volatile 同上。 */
    private volatile Boolean downloadToLocal;

    public MediaSettings(SessionMetaStore store,
                         @Value("${media.image.default-provider:}") String envDefaultProvider,
                         @Value("${media.image.download-to-local:true}") boolean envDownloadToLocal) {
        this.store = store;
        this.envDefaultProvider = envDefaultProvider == null ? "" : envDefaultProvider.strip();
        this.envDownloadToLocal = envDownloadToLocal;
        this.imageDefaultProvider = normalize(store.getConfig(KEY_IMAGE_DEFAULT));
        String dl = store.getConfig(KEY_DOWNLOAD_TO_LOCAL);
        this.downloadToLocal = parseBool(dl);
        log.info("媒体设置加载: 画图默认 provider={}（env 默认 {}）, 下载到本地={}（env 默认 {}）",
                this.imageDefaultProvider == null ? "未设置" : this.imageDefaultProvider,
                envDefaultProvider,
                this.downloadToLocal == null ? "未设置" : this.downloadToLocal,
                envDownloadToLocal);
    }

    /** 画图默认 provider 实例 id；未设置/空串 = 按 priority 选择。 */
    public String imageDefaultProvider() {
        String v = imageDefaultProvider;
        return v != null ? v : envDefaultProvider;
    }

    /** 画图默认 provider 来源（"db" / "default"，展示用）。 */
    public String imageDefaultProviderSource() {
        return imageDefaultProvider != null ? "db" : "default";
    }

    /** 远端图片是否下载到本地持久化（默认 true，解决临时 URL 过期）。 */
    public boolean downloadToLocal() {
        Boolean v = downloadToLocal;
        return v != null ? v : envDownloadToLocal;
    }

    /** 保存画图默认 provider（空串 = 清除，回退按 priority）。 */
    public void saveImageDefaultProvider(String raw) {
        String next = raw == null ? "" : raw.strip();
        store.putConfig(KEY_IMAGE_DEFAULT, next);
        this.imageDefaultProvider = normalize(next);
        log.info("画图默认 provider 已保存: {}（立即生效）",
                this.imageDefaultProvider == null ? "(空，按优先级)" : this.imageDefaultProvider);
    }

    /** 保存下载到本地开关。 */
    public void saveDownloadToLocal(boolean value) {
        store.putConfig(KEY_DOWNLOAD_TO_LOCAL, String.valueOf(value));
        this.downloadToLocal = value;
        log.info("画图下载到本地已保存: {}（立即生效）", value);
    }

    /** db 值规范化：null/空白 → null（未设置）；其余原样返回。 */
    private static String normalize(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.strip();
    }

    /** db 值解析："true"/"false" → Boolean，其余（含 null）→ null（未设置）。 */
    private static Boolean parseBool(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        if ("true".equalsIgnoreCase(raw.strip())) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(raw.strip())) {
            return Boolean.FALSE;
        }
        return null;
    }
}
