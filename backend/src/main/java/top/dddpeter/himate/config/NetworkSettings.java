package top.dddpeter.himate.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.server.ConfigurableWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.SessionMetaStore;

import java.net.InetAddress;
import java.util.Locale;

/**
 * 服务监听（设置 → 运行环境）：绑定范围 = 仅本机（127.0.0.1）或局域网（0.0.0.0），
 * 存 SQLite {@code app_config}，env/yml 只作首次默认值。
 *
 * <p>动机：桌面端固定端口（壳传 {@code --server.port=18089}）之后，A2A 协作、metric
 * 采集等外部集成需要「局域网可达」的开关；但绑定地址是 Web 容器创建期决定的，运行中
 * 改不了——界面保存落库，重启后由本类的 {@link WebServerFactoryCustomizer} 在容器
 * 创建前套用。配套的回环过滤（{@link LocalOnlyFilter}）动态读这里：
 * <ul>
 *   <li>切到「仅本机」：过滤立即拒绝外部来源（安全方向即时生效）；</li>
 *   <li>切到「局域网」：需重启（绑定不变时过滤放开外部也进不来）。</li>
 * </ul>
 *
 * <p>优先级：db（界面保存过）&gt; SERVER_ADDRESS env / yml 默认 127.0.0.1，与日志目录
 * 同一语义——未设置时本类不碰容器地址，完全保留 yml/env 行为。端口不在此管：
 * 桌面壳固定传 18089（被占回退随机端口），dev 走 yml 8080。
 */
@Component
public class NetworkSettings implements WebServerFactoryCustomizer<ConfigurableWebServerFactory> {

    private static final Logger log = LoggerFactory.getLogger(NetworkSettings.class);

    /** app_config 中的配置键。 */
    public static final String CONFIG_KEY = "server.network.mode";

    /** 仅本机模式（绑定 127.0.0.1）。 */
    public static final String MODE_LOCAL = "local";
    /** 局域网模式（绑定 0.0.0.0）。 */
    public static final String MODE_LAN = "lan";

    private final SessionMetaStore store;
    /** env/yml 的首次默认值（himate.api.local-only，仅在界面从未设置时兜底）。 */
    private final boolean envLocalOnly;

    /** db 期望模式；null = 界面从未设置。volatile：保存线程写、过滤请求线程读。 */
    private volatile String mode;

    /** 本进程启动时实际套用的模式（restartRequired 判定基准）。 */
    private final String activeMode;

    public NetworkSettings(SessionMetaStore store,
                           @Value("${himate.api.local-only:true}") boolean envLocalOnly) {
        this.store = store;
        this.envLocalOnly = envLocalOnly;
        String saved = null;
        try {
            saved = store.getConfig(CONFIG_KEY);
        } catch (RuntimeException e) {
            log.warn("服务监听模式读取失败（按 env 默认处理）: {}", e.getMessage());
        }
        this.mode = normalize(saved);
        // 本进程实际生效：db 有值按 db；否则按 env 默认（local-only=true → 仅本机）
        this.activeMode = this.mode != null ? this.mode : (envLocalOnly ? MODE_LOCAL : MODE_LAN);
        log.info("服务监听: active={}（bind {}）, db={}（重启生效）",
                activeMode, resolveAddress(activeMode), this.mode == null ? "未设置" : this.mode);
    }

    /** db 中已保存的模式；null = 界面从未设置（展示「默认」来源用）。 */
    public String dbMode() {
        return mode;
    }

    /** 期望模式（db 值；从未设置时按 env 默认派生，始终非 null）。 */
    public String desiredMode() {
        String m = mode;
        return m != null ? m : (envLocalOnly ? MODE_LOCAL : MODE_LAN);
    }

    /** 本进程启动时实际生效的模式。 */
    public String activeMode() {
        return activeMode;
    }

    /** 期望与生效不一致 = 需要重启才能切到新绑定范围。 */
    public boolean restartRequired() {
        return !desiredMode().equals(activeMode);
    }

    /**
     * 回环过滤开关（{@link LocalOnlyFilter} 每请求动态读取）：
     * 期望为局域网即放行外部来源——切「仅本机」立即拒绝（安全方向即时生效），
     * 切「局域网」在绑定变更（重启）前对局域网本就不可达，放开无副作用。
     */
    public boolean localOnly() {
        return !MODE_LAN.equals(desiredMode());
    }

    /** 期望模式对应的绑定地址文本（127.0.0.1 / 0.0.0.0，展示与 API 用）。 */
    public static String addressText(String mode) {
        return MODE_LAN.equals(mode) ? "0.0.0.0" : "127.0.0.1";
    }

    /**
     * 保存监听模式（local / lan，大小写不敏感），落库并立即影响回环过滤。
     * 绑定地址变更需重启（{@link #restartRequired()}）。
     */
    public String save(String raw) {
        String next = normalize(raw);
        if (next == null) {
            throw new IllegalArgumentException("非法的监听模式：" + raw + "（仅支持 local / lan）");
        }
        store.putConfig(CONFIG_KEY, next);
        this.mode = next;
        log.info("服务监听模式已保存: {}（重启后绑定 {}）", next, addressText(next));
        return next;
    }

    /**
     * 容器创建前套用绑定地址：仅当界面设置过才覆盖，未设置时完全保留 yml/env 行为。
     * 地址解析失败按不覆盖降级（保持原配置，不阻断启动）。
     */
    @Override
    public void customize(ConfigurableWebServerFactory factory) {
        if (mode == null) {
            return;
        }
        InetAddress address = resolveAddress(mode);
        if (address != null) {
            factory.setAddress(address);
            log.info("Web 容器绑定地址: {}（{}）", address.getHostAddress(), mode);
        }
    }

    /** db 值规范化：local/lan（大小写不敏感）原样返回，其余（含 null/空）返回 null。 */
    static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String v = raw.strip().toLowerCase(Locale.ROOT);
        return MODE_LAN.equals(v) ? MODE_LAN : MODE_LOCAL.equals(v) ? MODE_LOCAL : null;
    }

    /** 模式 → 绑定地址（字面量 IP，无 DNS；解析失败返回 null 降级）。 */
    private static InetAddress resolveAddress(String mode) {
        try {
            return InetAddress.getByName(addressText(mode));
        } catch (Exception e) {
            log.warn("绑定地址解析失败（保持原配置）: {}", e.getMessage());
            return null;
        }
    }
}
