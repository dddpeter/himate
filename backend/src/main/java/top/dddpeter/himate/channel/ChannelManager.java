package top.dddpeter.himate.channel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 渠道管理器（PLAN-CHANNEL-GATEWAY §二）：按 type 注册通道，管理启停与监听分发。
 * 一期只有飞书一个实现；注册表结构天然支持后续多通道（Telegram/钉钉各加一个 bean）。
 *
 * <p>配置热生效：保存配置后 {@link #startEnabled()} 重读配置 diff 启停（启用且未跑→start，
 * 停用且在跑→stop），不重启进程。
 */
@Component
public class ChannelManager {

    private static final Logger log = LoggerFactory.getLogger(ChannelManager.class);

    private final List<Channel> channels = new CopyOnWriteArrayList<>();
    private final FeishuSettings settings;
    private final ChannelBindingRegistry bindings;
    private volatile Channel.ChannelListener listener;

    public ChannelManager(FeishuChannel feishu, FeishuSettings settings, ChannelBindingRegistry bindings) {
        this.channels.add(feishu);
        this.settings = settings;
        this.bindings = bindings;
    }

    /** 挂全局监听（派发器；启动期调用一次）。 */
    public void setListener(Channel.ChannelListener listener) {
        this.listener = listener;
    }

    /** 按当前配置 diff 启停全部通道（启动时与每次保存配置后调用）。 */
    public void startEnabled() {
        Channel.ChannelListener l = listener;
        for (Channel channel : channels) {
            boolean shouldRun = enabled(channel.type());
            boolean running = channel.running();
            try {
                if (shouldRun && !running && l != null) {
                    channel.start(l);
                    log.info("通道已启动: {}", channel.type());
                } else if (!shouldRun && running) {
                    channel.stop();
                    log.info("通道已停止（配置禁用）: {}", channel.type());
                }
            } catch (Exception e) {
                log.warn("通道启停失败: type={} {}", channel.type(), e.getMessage());
            }
        }
    }

    /** 全停（进程退出）。 */
    public void stopAll() {
        for (Channel channel : channels) {
            try {
                channel.stop();
            } catch (Exception ignore) {
                // 退出路径尽力而为
            }
        }
    }

    /** 发文本到指定渠道会话（通道未跑/不存在则静默丢——出站不因通道离线炸调用方）。 */
    public void sendText(String channelType, String chatId, String text) {
        for (Channel channel : channels) {
            if (channel.type().equals(channelType)) {
                try {
                    channel.sendText(new ChannelTarget(channelType, chatId), text);
                } catch (Exception e) {
                    log.warn("渠道发送失败: type={} chat={} {}", channelType, chatId, e.getMessage());
                }
                return;
            }
        }
        log.warn("渠道不存在，丢弃出站: type={} chat={}", channelType, chatId);
    }

    /** 发文本并引用渠道侧消息（通道不支持引用时降级普通发送；通道未跑则静默丢）。 */
    public void sendReply(String channelType, String chatId, String replyToMessageId, String text) {
        for (Channel channel : channels) {
            if (channel.type().equals(channelType)) {
                try {
                    channel.sendReply(new ChannelTarget(channelType, chatId), replyToMessageId, text);
                } catch (Exception e) {
                    log.warn("渠道引用发送失败: type={} chat={} {}", channelType, chatId, e.getMessage());
                }
                return;
            }
        }
        log.warn("渠道不存在，丢弃出站: type={} chat={}", channelType, chatId);
    }

    /** 渠道运行状态（设置页展示；含通道状态机 state/lastError，PLAN-FEISHU-UPGRADE §二.6）。 */
    public Map<String, Object> status() {
        FeishuSettings.Config cfg = settings.current();
        Channel feishu = channels.get(0);
        boolean credsReady = !cfg.appId().isBlank() && !cfg.appSecret().isBlank();
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("type", feishu.type());
        out.put("enabled", cfg.enabled());
        out.put("running", feishu.running());
        out.put("streaming", cfg.streamingEnabled());
        out.put("groupMention", cfg.groupMentionEnabled());
        out.putAll(feishu.status());
        out.put("credsReady", credsReady);
        out.put("appId", cfg.appId());
        out.put("allowedSenderIds", cfg.allowedSenderIds());
        out.put("allowedChatIds", cfg.allowedChatIds());
        out.put("bindings", bindings.list());
        return out;
    }

    /** 保存配置并 diff 启停（设置页保存后调用）。 */
    public FeishuSettings.Config saveConfig(FeishuSettings.Config next) {
        FeishuSettings.Config saved = settings.save(next);
        startEnabled();
        return saved;
    }

    /** 供派发器/Controller 拿当前飞书配置。 */
    public FeishuSettings.Config feishuConfig() {
        return settings.current();
    }

    private boolean enabled(String type) {
        FeishuSettings.Config cfg = settings.current();
        return cfg.enabled() && !cfg.appId().isBlank() && !cfg.appSecret().isBlank();
    }
}
