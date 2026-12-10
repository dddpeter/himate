package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.channel.ChannelManager;
import top.dddpeter.himate.channel.FeishuSettings;

import java.util.List;
import java.util.Map;

/**
 * 渠道管理端点（PLAN-CHANNEL-GATEWAY P1）：状态/配置保存/绑定列表/绑定解绑。
 * 与本地工具端点同面（/api/v1/himate 下，经鉴权与回环过滤）。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class ChannelController {

    private static final Logger log = LoggerFactory.getLogger(ChannelController.class);

    private final ChannelManager channels;
    private final top.dddpeter.himate.channel.ChannelBindingRegistry bindings;

    public ChannelController(ChannelManager channels,
                             top.dddpeter.himate.channel.ChannelBindingRegistry bindings) {
        this.channels = channels;
        this.bindings = bindings;
    }

    /** 渠道状态：启用/连接/凭证就绪/白名单/绑定列表。 */
    @GetMapping("/channels/feishu")
    public Map<String, Object> status() {
        return channels.status();
    }

    /** 保存配置并 diff 启停（凭证写 ~/.himate/channels/feishu.json，权限 600）。 */
    @PostMapping("/channels/feishu")
    public Map<String, Object> save(@RequestBody Map<String, Object> body) {
        try {
            boolean enabled = Boolean.parseBoolean(String.valueOf(body.getOrDefault("enabled", false)));
            String appId = str(body.get("appId"));
            String appSecret = str(body.get("appSecret"));
            FeishuSettings.Config current = channels.feishuConfig();
            // 掩码值/留空 = 不改（与 secret 留空同语义）：后端 status 回传掩码，
            // 前端若把它当真值回传会把配置写坏（已发生过：cli_a9***）
            if (appId.isBlank() || appId.endsWith("***")) {
                appId = current.appId();
            }
            // 密钥留空 = 不改（编辑表单不回传明文）
            String secret = appSecret.isBlank() ? current.appSecret() : appSecret;
            if (enabled && (appId.isBlank() || secret.isBlank())) {
                return Map.of("ok", false, "error", "启用前需填 App ID 与 App Secret");
            }
            FeishuSettings.Config next = new FeishuSettings.Config(
                    enabled, appId, secret,
                    // streaming 未回传 = 沿用当前值（save 内再兜底）
                    body.containsKey("streaming")
                            ? Boolean.parseBoolean(String.valueOf(body.get("streaming")))
                            : null,
                    // groupMention 同口径：未回传 = 沿用当前值
                    body.containsKey("groupMention")
                            ? Boolean.parseBoolean(String.valueOf(body.get("groupMention")))
                            : null,
                    strList(body.get("allowedSenderIds")),
                    strList(body.get("allowedChatIds")));
            FeishuSettings.Config saved = channels.saveConfig(next);
            log.info("飞书通道配置已更新: enabled={} streaming={} senders={} chats={}",
                    saved.enabled(), saved.streamingEnabled(),
                    saved.allowedSenderIds().size(), saved.allowedChatIds().size());
            return Map.of("ok", true, "running", channels.status().get("running"));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Map.of("ok", false, "error", e.getMessage());
        }
    }

    /** 解绑渠道会话。 */
    @PostMapping("/channels/feishu/unbind")
    public Map<String, Object> unbind(@RequestBody Map<String, Object> body) {
        String chatId = str(body.get("chatId"));
        if (chatId.isBlank()) {
            return Map.of("ok", false, "error", "缺少 chatId");
        }
        boolean done = bindings.unbind("feishu", chatId);
        return done ? Map.of("ok", true) : Map.of("ok", false, "error", "绑定不存在");
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static List<String> strList(Object o) {
        if (!(o instanceof List<?> list)) {
            return List.of();
        }
        return list.stream().map(String::valueOf).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }
}
