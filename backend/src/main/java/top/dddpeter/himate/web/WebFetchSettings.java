package top.dddpeter.himate.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.SessionMetaStore;

/**
 * 网页抓取运行时设置：总闸与 Jina 降级开关，存 SQLite {@code app_config}
 * （照 {@code tools.ShellSettings} 模式）。
 *
 * <p>yml（{@code agent.web.fetch.*}）只作为首次默认值；一旦管理界面写过就以库里的为准。
 * 工具每次调用都取当前值，改动下一轮对话即生效，无需重启或重建 assistant。
 */
@Component
public class WebFetchSettings {

    private static final Logger log = LoggerFactory.getLogger(WebFetchSettings.class);

    public static final String KEY_ENABLED = "tools.web.fetch.enabled";
    public static final String KEY_JINA = "tools.web.fetch.jina-enabled";

    private final SessionMetaStore store;

    private volatile boolean enabled;
    private volatile boolean jinaEnabled;

    public WebFetchSettings(SessionMetaStore store, WebFetchProperties properties) {
        this.store = store;
        this.enabled = Boolean.parseBoolean(readStored(KEY_ENABLED, String.valueOf(properties.isEnabled())));
        this.jinaEnabled = Boolean.parseBoolean(readStored(KEY_JINA, String.valueOf(properties.isJinaEnabled())));
        log.info("网页抓取设置: enabled={} jinaEnabled={}", enabled, jinaEnabled);
    }

    /** 总闸：关闭时工具对模型返回未开启提示。 */
    public boolean enabled() {
        return enabled;
    }

    public boolean setEnabled(boolean next) {
        this.enabled = next;
        persist(KEY_ENABLED, String.valueOf(next));
        log.info("网页抓取总闸切换为: {}", next);
        return next;
    }

    /** Jina Reader 降级开关：关闭后绝不向 r.jina.ai 发送 URL。 */
    public boolean jinaEnabled() {
        return jinaEnabled;
    }

    public boolean setJinaEnabled(boolean next) {
        this.jinaEnabled = next;
        persist(KEY_JINA, String.valueOf(next));
        log.info("Jina Reader 降级切换为: {}", next);
        return next;
    }

    private void persist(String key, String value) {
        try {
            store.putConfig(key, value);
        } catch (Exception e) {
            log.warn("网页抓取设置保存失败: key={} error={}", key, e.getMessage());
        }
    }

    private String readStored(String key, String fallback) {
        try {
            String v = store.getConfig(key);
            return v == null || v.isBlank() ? fallback : v;
        } catch (Exception e) {
            return fallback;
        }
    }
}
