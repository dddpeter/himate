package top.dddpeter.himate.channel;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 飞书通道配置（PLAN-CHANNEL-GATEWAY §一）：主存 {@code ~/.himate/channels/feishu.json}
 * （凭证+开关+白名单，权限 600），yml/env（{@code channels.feishu.*}）只作首次默认值——
 * 首启无配置文件时按 env 落一份，之后以文件为准（设置页保存写回文件）。
 *
 * <p>凭证不进 SQLite（与 mcp.json 同理：明文密钥文件统一放 ~/.himate 下收紧权限）。
 */
@Component
public class FeishuSettings {

    private static final Logger log = LoggerFactory.getLogger(FeishuSettings.class);

    /** 配置文件路径（~ 前缀自动展开；测试可覆盖）。 */
    public static final String DEFAULT_CONFIG_PATH = "~/.himate/channels/feishu.json";

    private final Path configPath;
    private final ObjectMapper json = new ObjectMapper();
    private final Object fileLock = new Object();

    private volatile Config config;

    /** feishu.json 结构。 */
    public record Config(boolean enabled, String appId, String appSecret,
                         List<String> allowedSenderIds, List<String> allowedChatIds) {
    }

    public FeishuSettings(@Value("${channels.feishu.config:" + DEFAULT_CONFIG_PATH + "}") String path,
                          @Value("${channels.feishu.enabled:false}") boolean envEnabled,
                          @Value("${channels.feishu.app-id:}") String envAppId,
                          @Value("${channels.feishu.app-secret:}") String envAppSecret) {
        String expanded = path.startsWith("~") ? path.replaceFirst("^~", System.getProperty("user.home")) : path;
        this.configPath = Path.of(expanded);
        this.config = loadOrCreate(envEnabled, envAppId, envAppSecret);
        log.info("飞书通道配置: path={} enabled={} senders={} chats={}",
                configPath, config.enabled(), config.allowedSenderIds().size(), config.allowedChatIds().size());
    }

    /** 当前配置（不可变快照）。 */
    public Config current() {
        return config;
    }

    /** 保存并热生效（下一条消息按新配置过滤；连接开关由 ChannelManager 监听 diff 决定启停）。 */
    public Config save(Config next) {
        synchronized (fileLock) {
            try {
                Files.createDirectories(configPath.getParent());
                String body = json.writerWithDefaultPrettyPrinter().writeValueAsString(next);
                Files.writeString(configPath, body);
                try {
                    Files.setPosixFilePermissions(configPath,
                            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
                } catch (UnsupportedOperationException ignore) {
                    // Windows 无 POSIX 权限：文件在用户目录下，风险可接受
                }
                this.config = next;
                log.info("飞书通道配置已保存: enabled={} senders={} chats={}",
                        next.enabled(), next.allowedSenderIds().size(), next.allowedChatIds().size());
                return next;
            } catch (Exception e) {
                throw new IllegalStateException("飞书通道配置保存失败：" + e.getMessage(), e);
            }
        }
    }

    /** 读取现有配置；无文件/解析失败时按 env 默认落一份（失败不阻塞启动，通道按禁用处理）。 */
    private Config loadOrCreate(boolean envEnabled, String envAppId, String envAppSecret) {
        try {
            if (Files.exists(configPath)) {
                Config c = json.readValue(Files.readString(configPath), Config.class);
                return normalize(c);
            }
        } catch (Exception e) {
            log.warn("飞书通道配置解析失败，按禁用处理: {} {}", configPath, e.getMessage());
            return new Config(false, "", "", List.of(), List.of());
        }
        Config seed = new Config(envEnabled, envAppId == null ? "" : envAppId,
                envAppSecret == null ? "" : envAppSecret, List.of(), List.of());
        try {
            save(seed);
        } catch (Exception e) {
            log.warn("飞书通道配置首次落盘失败（不阻塞启动）: {}", e.getMessage());
        }
        return seed;
    }

    /** null 归一 + trim，防手工编辑出 NPE。 */
    private static Config normalize(Config c) {
        return new Config(
                c.enabled(),
                c.appId() == null ? "" : c.appId().trim(),
                c.appSecret() == null ? "" : c.appSecret().trim(),
                c.allowedSenderIds() == null ? List.of() : c.allowedSenderIds(),
                c.allowedChatIds() == null ? List.of() : c.allowedChatIds());
    }
}
