package top.dddpeter.himate.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 本地命令运行模式（off / confirm / auto），存 SQLite {@code app_config}，运行时可切换。
 *
 * <p>这是第二层安全门：即使总闸 {@code agent.shell.allowed=true}，默认仍是 off/confirm；
 * 每次工具调用都取当前值，因此管理界面切换后立即生效。
 */
@Component
public class ShellModeStore {

    private static final Logger log = LoggerFactory.getLogger(ShellModeStore.class);

    public static final String CONFIG_KEY = "tools.shell.mode";
    public static final Set<String> MODES = Set.of("off", "confirm", "auto");
    public static final String DEFAULT_MODE = "confirm";

    private final top.dddpeter.himate.db.SessionMetaStore store;
    private volatile String mode;

    public ShellModeStore(top.dddpeter.himate.db.SessionMetaStore store, ShellProperties properties) {
        this.store = store;
        this.mode = normalize(readStored(properties.getMode()));
        log.info("本地命令模式: {}（总闸 allowed={}）", mode, properties.isAllowed());
    }

    public String mode() {
        return mode;
    }

    /** 修改模式并持久化；非法值抛 IllegalArgumentException。 */
    public String setMode(String next) {
        String normalized = normalize(next);
        if (!MODES.contains(normalized)) {
            throw new IllegalArgumentException("非法模式：" + next + "（可选 off/confirm/auto）");
        }
        this.mode = normalized;
        try {
            store.putConfig(CONFIG_KEY, normalized);
        } catch (Exception e) {
            log.warn("本地命令模式保存失败: {}", e.getMessage());
        }
        log.info("本地命令模式切换为: {}", normalized);
        return normalized;
    }

    private String readStored(String fallback) {
        try {
            String v = store.getConfig(CONFIG_KEY);
            return v == null || v.isBlank() ? fallback : v;
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String normalize(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase();
        return v.isEmpty() ? DEFAULT_MODE : v;
    }
}
