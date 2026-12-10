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

    /** feishu.json 结构。streaming 用包装类型承接旧配置缺字段（null）→ 默认开启（PLAN-FEISHU-STREAMING-CARD §四）。 */
    public record Config(boolean enabled, String appId, String appSecret,
                         Boolean streaming, Boolean groupMention,
                         List<String> allowedSenderIds, List<String> allowedChatIds) {

        /** 流式卡片开关：null（旧配置缺字段）= 开启；卡片链路任何失败自动降级同步全文路径。 */
        public boolean streamingEnabled() {
            return streaming == null || streaming;
        }

        /** 群聊 @ 触发开关：null（旧配置缺字段）= 关闭（新能力默认不开；群聊响应还须过 chat 白名单门）。 */
        public boolean groupMentionEnabled() {
            return groupMention != null && groupMention;
        }
    }

    public FeishuSettings(@Value("${channels.feishu.config:" + DEFAULT_CONFIG_PATH + "}") String path,
                          @Value("${channels.feishu.enabled:false}") boolean envEnabled,
                          @Value("${channels.feishu.app-id:}") String envAppId,
                          @Value("${channels.feishu.app-secret:}") String envAppSecret) {
        String expanded = path.startsWith("~")
        ? path.replaceFirst("^~", java.util.regex.Matcher.quoteReplacement(System.getProperty("user.home")))
        : path;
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
                // streaming 缺省（前端未回传/旧客户端）= 沿用当前值（首装无当前值时默认开启），
                // 防止表单回写把用户已显式关闭的开关翻回开启
                Boolean streaming = next.streaming() != null ? next.streaming()
                        : (config != null ? config.streamingEnabled() : Boolean.TRUE);
                // groupMention 同口径：缺省沿用当前值（首装默认关——新能力保守开启）
                Boolean groupMention = next.groupMention() != null ? next.groupMention()
                        : (config != null && config.groupMentionEnabled());
                FeishuSettings.Config normalized = normalize(new Config(
                        next.enabled(), next.appId(), next.appSecret(), streaming, groupMention,
                        next.allowedSenderIds(), next.allowedChatIds()));
                Files.createDirectories(configPath.getParent());
                String body = json.writerWithDefaultPrettyPrinter().writeValueAsString(normalized);
                Files.writeString(configPath, body);
                try {
                    Files.setPosixFilePermissions(configPath,
                            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
                } catch (UnsupportedOperationException ignore) {
                    // Windows 无 POSIX 权限：文件在用户目录下，风险可接受
                }
                this.config = normalized;
                log.info("飞书通道配置已保存: enabled={} streaming={} groupMention={} senders={} chats={}",
                        normalized.enabled(), normalized.streamingEnabled(), normalized.groupMentionEnabled(),
                        normalized.allowedSenderIds().size(), normalized.allowedChatIds().size());
                return normalized;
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
            return new Config(false, "", "", null, Boolean.FALSE, List.of(), List.of());
        }
        Config seed = new Config(envEnabled, envAppId == null ? "" : envAppId,
                envAppSecret == null ? "" : envAppSecret, null, null, List.of(), List.of());
        try {
            save(seed);
        } catch (Exception e) {
            log.warn("飞书通道配置首次落盘失败（不阻塞启动）: {}", e.getMessage());
        }
        return seed;
    }

    /** null 归一 + trim，防手工编辑出 NPE；save 同样走此口径（评审 P2-1：POST 缺字段防呆）。 */
    private static Config normalize(Config c) {
        return new Config(
                c.enabled(),
                c.appId() == null ? "" : c.appId().trim(),
                c.appSecret() == null ? "" : c.appSecret().trim(),
                c.streaming() == null || c.streaming(),
                c.groupMention() != null && c.groupMention(),
                c.allowedSenderIds() == null ? List.of() : c.allowedSenderIds(),
                c.allowedChatIds() == null ? List.of() : c.allowedChatIds());
    }
}
