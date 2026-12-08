package top.dddpeter.himate.channel;

import com.lark.oapi.event.EventDispatcher;
import com.lark.oapi.service.im.ImService;
import com.lark.oapi.service.im.v1.model.CreateMessageReactionReq;
import com.lark.oapi.service.im.v1.model.CreateMessageReactionReqBody;
import com.lark.oapi.service.im.v1.model.CreateMessageReactionResp;
import com.lark.oapi.service.im.v1.model.DeleteMessageReactionReq;
import com.lark.oapi.service.im.v1.model.P2MessageReadV1;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1;
import com.lark.oapi.service.im.v1.model.Emoji;
import com.lark.oapi.ws.Client;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.CopyOnWriteArraySet;

/**
 * 飞书通道（PLAN-CHANNEL-GATEWAY §二）：官方 SDK WebSocket 长连接收事件 + REST 发文本。
 * 无需公网回调——桌面/家用场景的决定性优势。线程纪律：WS 回调线程只做解析与投递，
 * 绝不进聊天链路（阻塞区在 {@link ChannelInboundDispatcher} 的执行器里）。
 */
@Component
public class FeishuChannel implements Channel {

    public static final String TYPE = "feishu";
    /** 出站单条上限（飞书文本消息 ~150KB，保守 4000 字符，超长截断加尾注）。 */
    static final int MAX_OUT_CHARS = 4000;

    private static final Logger log = LoggerFactory.getLogger(FeishuChannel.class);

    private final FeishuSettings settings;
    private volatile Client wsClient;
    private final CopyOnWriteArraySet<ChannelListener> listeners = new CopyOnWriteArraySet<>();

    public FeishuChannel(FeishuSettings settings) {
        this.settings = settings;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void start(ChannelListener listener) {
        FeishuSettings.Config cfg = settings.current();
        if (!cfg.enabled() || cfg.appId().isBlank() || cfg.appSecret().isBlank()) {
            throw new IllegalStateException("飞书通道未启用或凭证缺失（设置 → 渠道 配置后重试）");
        }
        listeners.add(listener);
        if (wsClient != null) {
            return; // 已在跑（多 listener 场景共用一条连接）
        }
        EventDispatcher dispatcher = EventDispatcher.newBuilder("", "")
                .onP2MessageReceiveV1(new ImService.P2MessageReceiveV1Handler() {
                    @Override
                    public void handle(P2MessageReceiveV1 event) {
                        onReceive(event);
                    }
                })
                // 已读回执等未注册事件：空 handler 吸收，消掉 HandlerNotFoundException ERROR 噪音
                .onP2MessageReadV1(new ImService.P2MessageReadV1Handler() {
                    @Override
                    public void handle(P2MessageReadV1 event) {
                        // 已读不需要动作
                    }
                })
                // 表情回应事件（Typing 回应自身会触发 created/deleted 推送，自激噪音）
                .onP2MessageReactionCreatedV1(new ImService.P2MessageReactionCreatedV1Handler() {
                    @Override
                    public void handle(com.lark.oapi.service.im.v1.model.P2MessageReactionCreatedV1 event) {
                        // 不动作
                    }
                })
                .onP2MessageReactionDeletedV1(new ImService.P2MessageReactionDeletedV1Handler() {
                    @Override
                    public void handle(com.lark.oapi.service.im.v1.model.P2MessageReactionDeletedV1 event) {
                        // 不动作
                    }
                })
                .build();
        Client client = new com.lark.oapi.ws.Client.Builder(cfg.appId(), cfg.appSecret())
                .eventHandler(dispatcher)
                .build();
        // SDK 内置重连（autoReconnect 默认开）；start 不阻塞（连接异步建立，失败由 SDK 重试，日志可见）
        client.start();
        this.wsClient = client;
        log.info("飞书 WS 长连接已启动: appId={} senders={} chats={}",
                mask(cfg.appId()), cfg.allowedSenderIds().size(), cfg.allowedChatIds().size());
    }

    @Override
    public void stop() {
        listeners.clear();
        wsClient = null; // SDK WS Client 无显式 close：进程内引用即弃，连接由 SDK 生命周期管理
        log.info("飞书 WS 长连接已停止");
    }

    @Override
    public boolean running() {
        return wsClient != null;
    }

    @Override
    public void sendText(ChannelTarget target, String text) {
        FeishuSettings.Config cfg = settings.current();
        if (cfg.appId().isBlank() || cfg.appSecret().isBlank()) {
            log.warn("飞书发送跳过（凭证缺失）: chat={}", target.chatId());
            return;
        }
        String body = truncate(text == null ? "" : text);
        com.lark.oapi.Client api = com.lark.oapi.Client.newBuilder(cfg.appId(), cfg.appSecret()).build();
        com.lark.oapi.service.im.v1.model.CreateMessageReq req =
                com.lark.oapi.service.im.v1.model.CreateMessageReq.newBuilder()
                        .receiveIdType("chat_id")
                        .createMessageReqBody(
                                com.lark.oapi.service.im.v1.model.CreateMessageReqBody.newBuilder()
                                        .receiveId(target.chatId())
                                        .msgType("text")
                                        .content("{\"text\":\"" + jsonEscape(body) + "\"}")
                                        .build())
                        .build();
        try {
            com.lark.oapi.service.im.v1.model.CreateMessageResp resp = api.im().v1().message().create(req);
            if (!resp.success()) {
                log.warn("飞书发送失败: chat={} code={} msg={}", target.chatId(), resp.getCode(), resp.getMsg());
            }
        } catch (Exception e) {
            log.warn("飞书发送异常: chat={} {}", target.chatId(), e.getMessage());
        }
    }

    /**
     * 「正在处理」视觉反馈：给用户原消息加 Typing 表情回应（飞书无原生 bot typing API，
     * 社区通行方案即 reaction 模拟：OpenClaw/Hermes/CherryStudio 同款）。
     *
     * @return reactionId（删除用）；失败返回 null（反馈失败不影响主链路）
     */
    String addTypingReaction(String messageId) {
        FeishuSettings.Config cfg = settings.current();
        if (cfg.appId().isBlank() || cfg.appSecret().isBlank()) {
            return null;
        }
        try {
            com.lark.oapi.Client api = com.lark.oapi.Client.newBuilder(cfg.appId(), cfg.appSecret()).build();
            CreateMessageReactionReq req = CreateMessageReactionReq.newBuilder()
                    .messageId(messageId)
                    .createMessageReactionReqBody(CreateMessageReactionReqBody.newBuilder()
                            .reactionType(Emoji.newBuilder().emojiType("Typing").build())
                            .build())
                    .build();
            CreateMessageReactionResp resp = api.im().v1().messageReaction().create(req);
            if (resp.success() && resp.getData() != null) {
                return resp.getData().getReactionId();
            }
            log.debug("Typing 回应失败: code={} msg={}", resp.getCode(), resp.getMsg());
        } catch (Exception e) {
            log.debug("Typing 回应异常: {}", e.getMessage());
        }
        return null;
    }

    /** 移除 Typing 回应（回复发出/失败后调用）；reactionId 无效时静默。 */
    void removeTypingReaction(String messageId, String reactionId) {
        if (reactionId == null || reactionId.isBlank()) {
            return;
        }
        try {
            FeishuSettings.Config cfg = settings.current();
            com.lark.oapi.Client api = com.lark.oapi.Client.newBuilder(cfg.appId(), cfg.appSecret()).build();
            api.im().v1().messageReaction().delete(DeleteMessageReactionReq.newBuilder()
                    .messageId(messageId)
                    .reactionId(reactionId)
                    .build());
        } catch (Exception e) {
            log.debug("Typing 回应移除失败: {}", e.getMessage());
        }
    }

    /** WS 事件回调：只解析与转发，不阻塞（线程纪律）。 */
    private void onReceive(P2MessageReceiveV1 event) {
        try {
            var msg = event.getEvent().getMessage();
            var sender = event.getEvent().getSender().getSenderId().getOpenId();
            String chatId = msg.getChatId();
            String chatType = "p2p".equals(msg.getChatType()) ? "p2p" : "group";
            String text = extractText(msg.getContent());
            long ts = System.currentTimeMillis();
            try {
                ts = Long.parseLong(msg.getCreateTime()) / 1000;
            } catch (Exception ignore) {
                // 时间戳解析失败用当前时间，仅影响展示
            }
            boolean mentionMe = "p2p".equals(chatType); // 群聊 @判定一期不做（p2p only），群聊事件由派发器白名单+mention 双门拦
            InboundMessage inbound = new InboundMessage(TYPE, chatId, chatType, sender, text, mentionMe, ts,
                    msg.getMessageId());
            for (ChannelListener l : listeners) {
                l.onMessage(inbound);
            }
        } catch (Exception e) {
            log.warn("飞书事件解析失败: {}", e.getMessage());
        }
    }

    /** content JSON 里取纯文本（{"text":"..."}），JSON 解析失败回退原文。 */
    static String extractText(String content) {
        if (content == null) {
            return "";
        }
        int idx = content.indexOf("\"text\"");
        if (idx < 0) {
            return content;
        }
        int quote = content.indexOf('"', content.indexOf(':', idx) + 1);
        if (quote < 0) {
            return content;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = quote + 1; i < content.length(); i++) {
            char c = content.charAt(i);
            if (c == '\\') {
                i++;
                if (i < content.length()) {
                    char n = content.charAt(i);
                    char rep = switch (n) {
                        case 'n' -> '\n';
                        case 't' -> '\t';
                        case '"' -> '"';
                        case '\\' -> '\\';
                        case 'u' -> {
                            if (i + 4 < content.length()) {
                                try {
                                    int code = Integer.parseInt(content.substring(i + 1, i + 5), 16);
                                    // 4 位十六进制已消费：跳过后续循环 i++ 会再走 1 格，这里提前推进 3 格
                                    i += 4;
                                    yield (char) code;
                                } catch (NumberFormatException e) {
                                    yield '\\';
                                }
                            }
                            yield '\\';
                        }
                        default -> n;
                    };
                    sb.append(rep);
                }
            } else if (c == '"') {
                break;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 超长截断（方案口径：单条 ~4000 字，超长一期直接截断，转文件二期做）。 */
    static String truncate(String text) {
        if (text.length() <= MAX_OUT_CHARS) {
            return text;
        }
        return text.substring(0, MAX_OUT_CHARS) + "\n…（内容过长已截断，完整结果见 HiMate 界面）";
    }

    /** JSON 字符串转义（出站 content 手拼，防引号/换行破坏结构）。 */
    static String jsonEscape(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.toString();
    }

    private static String mask(String appId) {
        return appId.length() <= 6 ? "***" : appId.substring(0, 6) + "***";
    }
}
