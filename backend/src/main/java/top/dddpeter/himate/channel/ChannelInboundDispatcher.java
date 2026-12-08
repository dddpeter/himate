package top.dddpeter.himate.channel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import top.dddpeter.himate.model.ChatRequest;
import top.dddpeter.himate.model.ChatResponse;
import top.dddpeter.himate.service.HiMateService;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 渠道入站派发器（PLAN-CHANNEL-GATEWAY §二入站流）：白名单过滤 → 绑定解析/建会话 →
 * 调 {@link HiMateService#chat}（同步聊天链路，会话锁天然串行）→ 收尾把最终文本回渠道。
 *
 * <p>线程纪律：WS 回调线程只做解析转发；真正进聊天链路的活在这里的<b>有界池</b>里干——
 * 逐会话串行由 HiMateService 会话锁保证，本池只保证「不占 WS 回调线程」与「队列满即回忙」，
 * 永不堆积。
 */
@Component
public class ChannelInboundDispatcher implements Channel.ChannelListener {

    private static final Logger log = LoggerFactory.getLogger(ChannelInboundDispatcher.class);
    /** 有界队列容量：个人代理场景同时在跑的渠道消息极少，8 足够。 */
    private static final int MAX_PENDING = 8;

    private final ChannelManager channels;
    private final ChannelBindingRegistry bindings;
    private final FeishuSettings feishuSettings;
    private final HiMateService hiMateService;
    /** 飞书通道直引（Typing 回应等消息级操作；null=非飞书实现，null 安全） */
    private final FeishuChannel feishuChannel;
    private final ThreadPoolExecutor executor;

    public ChannelInboundDispatcher(ChannelManager channels,
                                    ChannelBindingRegistry bindings,
                                    FeishuSettings feishuSettings,
                                    HiMateService hiMateService,
                                    FeishuChannel feishuChannel) {
        this.channels = channels;
        this.bindings = bindings;
        this.feishuSettings = feishuSettings;
        this.hiMateService = hiMateService;
        this.feishuChannel = feishuChannel;
        this.executor = new ThreadPoolExecutor(2, 2, 60, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(MAX_PENDING),
                r -> {
                    Thread t = new Thread(r, "channel-dispatch");
                    t.setDaemon(true);
                    return t;
                },
                // 队列满：CallerRunsPolicy 会把活干在 WS 回调线程上（违反线程纪律），
                // AbortPolicy 抛 RejectedExecutionException 由 onMessage 捕获转忙态卡
                new ThreadPoolExecutor.AbortPolicy());
    }

    /** 启动时把自身挂到全局监听并按配置启动已启用通道。 */
    @PostConstruct
    public void attach() {
        channels.setListener(this);
        channels.startEnabled();
    }

    @PreDestroy
    public void detach() {
        executor.shutdownNow();
        channels.stopAll();
    }

    @Override
    public void onMessage(InboundMessage msg) {
        try {
            executor.execute(() -> dispatch(msg));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            channels.sendText(msg.channelType(), msg.chatId(), "忙：已有任务在处理，稍后再发。");
        }
    }

    private void dispatch(InboundMessage msg) {
        // 「正在处理」反馈：用户原消息加 Typing 表情回应（飞书无原生 typing API 的通行模拟方案）
        String typingReactionId = feishuChannel.addTypingReaction(msg.messageId());
        try {
            if (!allowed(msg)) {
                log.info("渠道消息被白名单拦截: type={} chat={} sender={}",
                        msg.channelType(), msg.chatId(), msg.senderId());
                return;
            }
            if (msg.text() == null || msg.text().isBlank()) {
                return;
            }
            String sessionId = bindings.resolve(msg.channelType(), msg.chatId())
                    .orElseGet(() -> {
                        String sid = UUID.randomUUID().toString();
                        bindings.bind(msg.channelType(), msg.chatId(), sid);
                        return sid;
                    });
            ChatRequest request = new ChatRequest();
            request.setMessage(msg.text());
            request.setSessionId(sessionId);
            ChatResponse response = hiMateService.chat(request);
            String reply;
            if (response == null) {
                reply = "（本轮没有产出可见回复）";
            } else if ("error".equals(response.getType())) {
                reply = "出错了：" + response.getContent();
            } else {
                reply = response.getContent() == null || response.getContent().isBlank()
                        ? "（本轮没有产出可见回复）" : response.getContent();
            }
            channels.sendText(msg.channelType(), msg.chatId(), reply);
        } catch (Exception e) {
            log.warn("渠道消息派发失败: type={} chat={} {}", msg.channelType(), msg.chatId(), e.getMessage());
            try {
                channels.sendText(msg.channelType(), msg.chatId(), "处理失败：" + e.getMessage());
            } catch (Exception ignore) {
                // 回执失败只留日志
            }
        } finally {
            feishuChannel.removeTypingReaction(msg.messageId(), typingReactionId);
        }
    }

    /**
     * 白名单（个人代理口径 2026-12-08：空 = 全允许，主人自己填名单时才收紧）。
     * p2p only（群聊一期不启用，直接拒）；名单非空时双命中（sender×chat）才放行。
     */
    private boolean allowed(InboundMessage msg) {
        if (!"p2p".equals(msg.chatType())) {
            return false;
        }
        FeishuSettings.Config cfg = feishuSettings.current();
        Set<String> senders = lower(cfg.allowedSenderIds());
        Set<String> chats = lower(cfg.allowedChatIds());
        boolean senderOk = senders.isEmpty() || senders.contains(msg.senderId().toLowerCase());
        boolean chatOk = chats.isEmpty() || chats.contains(msg.chatId().toLowerCase());
        return senderOk && chatOk;
    }

    private static Set<String> lower(List<String> list) {
        return list == null ? Set.of()
                : list.stream().map(s -> s.trim().toLowerCase()).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
    }
}
