package top.dddpeter.himate.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.SessionMetaStore;

/**
 * 共享记忆（OpenViking）连接配置：SQLite {@code app_config} 落库，env 只作为首次默认值。
 *
 * <p>优先级：库内配置 &gt; env（{@code openviking.*}）&gt; 内置默认值。一旦在管理界面保存过，
 * env 变更不再生效（与模型档案一致的语义）。配置在内存里保存为不可变快照，
 * 读取方（{@link OpenVikingClient}）每次调用取 {@link #current()}，因此保存后无需重启、
 * 也无需重建 assistant 缓存。
 *
 * <p>apiKey 永不回显、不落日志；{@link #describe()} 只暴露 hasApiKey 标记。
 *
 * <p><b>存储说明</b>：apiKey 目前以明文序列化进 SQLite {@code app_config}（{@code shared_memory.openviking}）。
 * 本机单用户场景下视为可接受的取舍；请把 {@code db/himate.db} 当敏感文件看待（支持整库拷贝/备份），
 * 不要上传到共享位置。后续若要增强，可改为机器绑定密钥加密后落库。
 */
@Component
public class SharedMemorySettings {

    private static final Logger log = LoggerFactory.getLogger(SharedMemorySettings.class);

    /** app_config 中的配置键。 */
    public static final String CONFIG_KEY = "shared_memory.openviking";

    static final String DEFAULT_BASE_URL = "http://10.16.11.90:1933";
    static final String DEFAULT_SESSION_PREFIX = "himate";
    static final int DEFAULT_SEARCH_LIMIT = 5;
    /** 检索条数钳制区间上限。 */
    public static final int MAX_SEARCH_LIMIT = 20;

    /** 生效配置快照。apiKey 为空表示不带鉴权头。 */
    public record Cfg(boolean enabled, String baseUrl, String apiKey, String sessionPrefix, int searchLimit) {

        /** 规范化：去空白、补默认值、检索条数钳制到 1~20。 */
        public Cfg normalized() {
            String url = baseUrl == null ? "" : baseUrl.trim();
            if (url.isEmpty()) {
                url = DEFAULT_BASE_URL;
            }
            while (url.endsWith("/")) {
                url = url.substring(0, url.length() - 1);
            }
            String prefix = sessionPrefix == null ? "" : sessionPrefix.trim();
            if (prefix.isEmpty()) {
                prefix = DEFAULT_SESSION_PREFIX;
            }
            int limit = Math.max(1, Math.min(MAX_SEARCH_LIMIT, searchLimit));
            return new Cfg(enabled, url, apiKey == null ? "" : apiKey.trim(), prefix, limit);
        }
    }

    private final SessionMetaStore store;
    private final ObjectMapper mapper;
    private final Cfg envDefaults;
    private volatile Cfg current;
    private volatile String source;

    @Autowired
    public SharedMemorySettings(SessionMetaStore store, ObjectMapper mapper, Environment env) {
        this.store = store;
        this.mapper = mapper;
        this.envDefaults = new Cfg(
                Boolean.parseBoolean(env.getProperty("openviking.enabled", "false")),
                env.getProperty("openviking.base-url", DEFAULT_BASE_URL),
                env.getProperty("openviking.api-key", ""),
                env.getProperty("openviking.session-prefix", DEFAULT_SESSION_PREFIX),
                env.getProperty("openviking.search-limit", Integer.class, DEFAULT_SEARCH_LIMIT)).normalized();
        Cfg stored = loadStored();
        this.current = stored != null ? stored : envDefaults;
        this.source = stored != null ? "db" : "env";
        log.info("共享记忆配置: enabled={} baseUrl={} hasApiKey={} source={}",
                current.enabled(), current.baseUrl(), !current.apiKey().isEmpty(), source);
    }

    /** 固定配置模式（测试/直连用：不落库、不做 DB 读写）。 */
    public SharedMemorySettings(Cfg cfg) {
        this.store = null;
        this.mapper = new ObjectMapper();
        this.envDefaults = cfg.normalized();
        this.current = envDefaults;
        this.source = "fixed";
    }

    /** 当前生效配置快照。 */
    public Cfg current() {
        return current;
    }

    public boolean enabled() {
        return current.enabled();
    }

    /** 配置来源：db（管理界面保存过）/ env（来自环境变量默认值）。 */
    public String source() {
        return source;
    }

    /**
     * 保存配置（整体覆盖）并立即生效。
     *
     * @throws IllegalStateException 固定配置模式（测试）下不可保存
     */
    public void save(Cfg cfg) {
        Cfg next = cfg.normalized();
        if (store != null) {
            try {
                store.putConfig(CONFIG_KEY, mapper.writeValueAsString(next));
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("配置序列化失败: " + e.getMessage(), e);
            }
            source = "db";
        }
        current = next;
        log.info("共享记忆配置已更新: enabled={} baseUrl={} hasApiKey={} searchLimit={}",
                next.enabled(), next.baseUrl(), !next.apiKey().isEmpty(), next.searchLimit());
    }

    /** 供管理界面读取的可回显字段（不含 apiKey 本体）。 */
    public java.util.Map<String, Object> describe() {
        Cfg c = current;
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("enabled", c.enabled());
        m.put("source", source);
        m.put("baseUrl", c.baseUrl());
        m.put("sessionPrefix", c.sessionPrefix());
        m.put("searchLimit", c.searchLimit());
        m.put("hasApiKey", !c.apiKey().isEmpty());
        return m;
    }

    private Cfg loadStored() {
        if (store == null) {
            return null;
        }
        String raw = store.getConfig(CONFIG_KEY);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return mapper.readValue(raw, Cfg.class).normalized();
        } catch (Exception e) {
            log.warn("共享记忆配置解析失败（回退 env 默认值）: {}", e.getMessage());
            return null;
        }
    }
}
