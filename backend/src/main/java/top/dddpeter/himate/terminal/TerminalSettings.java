package top.dddpeter.himate.terminal;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import top.dddpeter.himate.db.SessionMetaStore;

/**
 * 内嵌终端总闸（PLAN-TERMINAL，拍板 Q2=默认关）：终端是绕过 ShellGuard 的全权
 * 交互式 shell，与本地命令工具同口径——默认关闭，设置里显式开启才注册可用的
 * PTY 会话。持久化进 SQLite（{@link SessionMetaStore#putConfig}），改完即时生效：
 * 关闭后新建 WS 连接在鉴权阶段即被拒，已在跑的会话不受影响（用户可自行退出）。
 */
@Component
public class TerminalSettings {

    private static final Logger log = LoggerFactory.getLogger(TerminalSettings.class);

    private static final String KEY_ENABLED = "terminal.enabled";

    private final SessionMetaStore store;

    private volatile boolean enabled;

    public TerminalSettings(SessionMetaStore store) {
        this.store = store;
        this.enabled = readStored();
    }

    /** 总闸：关闭时新建终端 WS 连接一律拒绝（首条 auth 消息即回错误）。 */
    public boolean enabled() {
        return enabled;
    }

    /** 开关总闸并持久化。 */
    public boolean setEnabled(boolean next) {
        this.enabled = next;
        try {
            store.putConfig(KEY_ENABLED, String.valueOf(next));
        } catch (Exception e) {
            log.warn("内嵌终端开关保存失败: {}", e.getMessage());
        }
        log.info("内嵌终端总闸切换为: {}", next);
        return next;
    }

    private boolean readStored() {
        try {
            String v = store.getConfig(KEY_ENABLED);
            return v != null && Boolean.parseBoolean(v.trim());
        } catch (Exception e) {
            return false;
        }
    }
}
