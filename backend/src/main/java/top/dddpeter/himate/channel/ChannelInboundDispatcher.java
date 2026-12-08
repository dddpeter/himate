package top.dddpeter.himate.channel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import top.dddpeter.himate.model.ChatRequest;
import top.dddpeter.himate.model.ChatResponse;
import top.dddpeter.himate.service.HiMateService;
import top.dddpeter.himate.tools.FileStorageService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * 渠道入站派发器（PLAN-CHANNEL-GATEWAY §二入站流 / PLAN-FEISHU-UPGRADE §二.1、§二.4）：
 * 命令内联路由 → 白名单过滤 → 绑定解析/建会话 → 调 {@link HiMateService#chat}（同步聊天链路，
 * 会话锁天然串行）→ 收尾把最终文本引用回复回渠道；启动时游标补投递断线/重启期间的消息。
 *
 * <p>线程纪律：WS 回调线程只做解析转发与命令快操作；真正进聊天链路的活在这里的<b>有界池</b>里干——
 * 逐会话串行由 HiMateService 会话锁保证，本池只保证「不占 WS 回调线程」与「队列满即回忙」，
 * 永不堆积。
 */
@Component
@Order(20)
public class ChannelInboundDispatcher implements Channel.ChannelListener, ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ChannelInboundDispatcher.class);
    /** 有界队列容量：个人代理场景同时在跑的渠道消息极少，8 足够。 */
    private static final int MAX_PENDING = 8;
    /** 补投递单批消息上限（头部注明省略数，对齐 Pi BATCH_CAP 口径）。 */
    private static final int CATCH_UP_CAP = 50;
    /** 最近已派发消息 id（LRU）：WS 重放、补投递与实时事件竞态的精确去重。 */
    private static final int SEEN_CAP = 500;

    private final ChannelManager channels;
    private final ChannelBindingRegistry bindings;
    private final FeishuSettings feishuSettings;
    private final HiMateService hiMateService;
    /** 飞书通道直引（Typing 回应等消息级操作；null=非飞书实现，null 安全） */
    private final FeishuChannel feishuChannel;
    /** 附件落盘（与本地上传同口径：存储根目录相对名，路径校验复用 HiMateService.safeImagePath） */
    private final FileStorageService storage;
    private final ThreadPoolExecutor executor;

    public ChannelInboundDispatcher(ChannelManager channels,
                                    ChannelBindingRegistry bindings,
                                    FeishuSettings feishuSettings,
                                    HiMateService hiMateService,
                                    FeishuChannel feishuChannel,
                                    FileStorageService storage) {
        this.channels = channels;
        this.bindings = bindings;
        this.feishuSettings = feishuSettings;
        this.hiMateService = hiMateService;
        this.feishuChannel = feishuChannel;
        this.storage = storage;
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

    /** 最近已派发消息 id（访问序 LRU，超容量淘汰最旧）。 */
    private final LinkedHashMap<String, Boolean> seenMessages = new LinkedHashMap<>(256, 0.75f, false);

    /**
     * 场景注入块（新绑定会话首条渠道消息前置，对齐 Pi discordPrompt：告诉 agent 回复整段送达飞书，
     * 最终回答要完整自洽）。只注入一次落历史，后续消息裸文本。
     */
    static final String SCENE_PREAMBLE = "[本会话经飞书渠道远控：你的整段回复将作为一条消息发送到飞书，"
            + "中间过程与思考不会送达，最终回答需完整自洽；请控制长度（约 4000 字内）、避免 markdown 表格。"
            + "可发「状态」查询进度、「停止」叫停当前任务。]";

    /** 场景注入（PLAN-FEISHU-UPGRADE §二.5）：仅新绑定会话的首条渠道消息前置场景块。 */
    static String withScenePreamble(boolean newBinding, String text) {
        return newBinding ? SCENE_PREAMBLE + "\n\n" + text : text;
    }

    /** 启动期把自身挂到全局监听（先于建表，不做任何 DB 动作）。 */
    @PostConstruct
    public void attach() {
        channels.setListener(this);
    }

    /**
     * 表就绪后（绑定表 {@code @Order(10)} 建表补列）再启通道与补投递：
     * 先启 WS（实时消息恢复），再按游标补投递断线/重启期间的消息——
     * 补投递构建时即做消息级去重（{@link #seenMessages}），与 WS 实时事件竞态安全。
     */
    @Override
    public void run(ApplicationArguments args) {
        channels.startEnabled();
        catchUpMissed();
    }

    @PreDestroy
    public void detach() {
        executor.shutdownNow();
        channels.stopAll();
    }

    /** 标记消息已派发；返回 false 表示重复（跳过）。 */
    private boolean markSeen(String messageId) {
        if (messageId == null || messageId.isBlank()) {
            return true;
        }
        synchronized (seenMessages) {
            if (seenMessages.put(messageId, Boolean.TRUE) != null) {
                return false;
            }
            while (seenMessages.size() > SEEN_CAP) {
                Map.Entry<String, Boolean> eldest = seenMessages.entrySet().iterator().next();
                seenMessages.remove(eldest.getKey());
            }
            return true;
        }
    }

    /** 消息是否已在本次进程内派发过（只读，不落标记）。 */
    private boolean alreadySeen(String messageId) {
        synchronized (seenMessages) {
            return seenMessages.containsKey(messageId);
        }
    }

    @Override
    public void onMessage(InboundMessage msg) {
        // 频道命令内联执行（对齐 Pi：stop 必须能打断进行中的 turn，绝不排队）。
        // 线程纪律不破：cancelStream/activeStreams 是内存级快操作，出站一条 REST 发送可接受；
        // 真正进聊天链路的活仍然只在下方有界池里干。
        String command = parseCommand(msg.text());
        if (command != null) {
            if (allowed(msg)) {
                executeCommand(msg, command);
            }
            return;
        }
        if (!markSeen(msg.messageId())) {
            log.debug("渠道重复消息跳过: id={}", msg.messageId());
            return;
        }
        try {
            executor.execute(() -> dispatch(msg));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            channels.sendReply(msg.channelType(), msg.chatId(), msg.messageId(), "忙：已有任务在处理，稍后再发。");
        }
    }

    /**
     * 启动补投递（PLAN-FEISHU-UPGRADE §二.4，对齐 Pi catchUp）：逐绑定按游标拉历史，
     * 合格消息合成一批投给绑定会话。单绑定失败只跳过自身。
     */
    void catchUpMissed() {
        for (Map<String, Object> row : bindings.list()) {
            if (!FeishuChannel.TYPE.equals(String.valueOf(row.get("channel_type")))) {
                continue;
            }
            try {
                catchUpOne(String.valueOf(row.get("chat_id")));
            } catch (Exception e) {
                log.warn("渠道补投递失败: chat={} {}", row.get("chat_id"), e.getMessage());
            }
        }
    }

    /** 单绑定补投递：游标后的合格（非命令、非空、未见）消息合成一批，最新一条为触发消息。 */
    private void catchUpOne(String chatId) {
        ChannelBindingRegistry.Cursor cursor = bindings.cursor(FeishuChannel.TYPE, chatId).orElse(null);
        long from = cursor == null ? 0L : cursor.time();
        List<FeishuChannel.HistoryMessage> history = feishuChannel.listMessages(
                chatId, from, System.currentTimeMillis() + 60_000L);
        List<FeishuChannel.HistoryMessage> missed = history.stream()
                .filter(m -> m.text() != null && !m.text().isBlank())
                .filter(m -> parseCommand(m.text()) == null) // 命令是过期即弃的（对齐 Pi），不触发也不进批
                .filter(m -> !alreadySeen(m.messageId()))    // 与 WS 实时事件竞态：已派发的剔除
                .toList();
        if (missed.isEmpty()) {
            return;
        }
        String batch = buildCatchUpBatch(missed);
        FeishuChannel.HistoryMessage trigger = missed.get(missed.size() - 1);
        long newest = missed.stream().mapToLong(FeishuChannel.HistoryMessage::createTimeMs)
                .max().orElse(trigger.createTimeMs());
        InboundMessage inbound = new InboundMessage(FeishuChannel.TYPE, chatId, "p2p",
                trigger.senderId(), batch, true, trigger.createTimeMs(), trigger.messageId(),
                null, null, null);
        // 批内消息先标已见：WS 并发送达同一批消息时按重复跳过
        for (FeishuChannel.HistoryMessage m : missed) {
            markSeen(m.messageId());
        }
        if (!allowed(inbound)) {
            log.info("渠道补投递被白名单拦截: chat={}", chatId);
            return;
        }
        log.info("渠道补投递: chat={} 新增 {} 条", chatId, missed.size());
        try {
            executor.execute(() -> {
                dispatch(inbound);
                // 派发完成再推进游标（dispatch 内部自兜异常，正常返回即算处理过）
                bindings.setCursor(FeishuChannel.TYPE, chatId, trigger.messageId(), newest);
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            log.warn("渠道补投递被忙队列拒绝（跳过，等下轮触发）: chat={}", chatId);
        }
    }

    /**
     * 补投递批文本：单条直发（最常见：重启期间就一条），多条加头部注明条数，
     * 超过 {@link #CATCH_UP_CAP} 保留最新并注明省略数（对齐 Pi BatchWindow 口径）。
     */
    static String buildCatchUpBatch(List<FeishuChannel.HistoryMessage> missed) {
        List<FeishuChannel.HistoryMessage> kept = missed;
        int omitted = 0;
        if (missed.size() > CATCH_UP_CAP) {
            kept = missed.subList(missed.size() - CATCH_UP_CAP, missed.size());
            omitted = missed.size() - CATCH_UP_CAP;
        }
        if (kept.size() == 1 && omitted == 0) {
            return kept.get(0).text();
        }
        StringBuilder sb = new StringBuilder("[飞书补投递：距上次处理新增 ").append(missed.size()).append(" 条");
        if (omitted > 0) {
            sb.append("，最早 ").append(omitted).append(" 条已省略，以下为最新 ").append(kept.size()).append(" 条");
        }
        sb.append("]");
        for (FeishuChannel.HistoryMessage m : kept) {
            sb.append("\n- ").append(m.text());
        }
        return sb.toString();
    }

    /**
     * 频道命令解析（对齐 Pi COMMANDS）：{@code 停止/stop}、{@code 状态/status}，可带 {@code /} 前缀，
     * 大小写不敏感；整条消息命中才算命令，非命令返回 null。
     */
    static String parseCommand(String text) {
        if (text == null) {
            return null;
        }
        String t = text.trim().toLowerCase().replaceFirst("^/", "").trim();
        return switch (t) {
            case "停止", "stop" -> "stop";
            case "状态", "status" -> "status";
            default -> null;
        };
    }

    /** 执行频道命令（快操作，WS 回调线程内联）：stop 映射 {@link HiMateService#cancelStream}（PLAN-CHANNEL-GATEWAY §三预留）。 */
    private void executeCommand(InboundMessage msg, String command) {
        try {
            String sessionId = bindings.resolve(msg.channelType(), msg.chatId()).orElse(null);
            boolean streaming = sessionId != null && isStreaming(sessionId);
            String reply;
            if ("stop".equals(command)) {
                if (!streaming) {
                    reply = "当前没有正在生成的任务。";
                } else {
                    hiMateService.cancelStream(sessionId);
                    reply = "已叫停当前任务。";
                }
            } else {
                if (sessionId == null) {
                    reply = "尚未绑定会话：发任意消息即自动创建。";
                } else if (streaming) {
                    String head = activeUserMessage(sessionId);
                    reply = "生成中：" + (head == null ? "（任务摘要获取失败）" : head);
                } else {
                    reply = "空闲（会话 " + sessionId.substring(0, Math.min(8, sessionId.length())) + "）";
                }
            }
            channels.sendText(msg.channelType(), msg.chatId(), reply);
        } catch (Exception e) {
            // 命令失败只留日志（多为瞬时发送失败），不影响后续消息
            log.warn("渠道命令执行失败: cmd={} chat={} {}", command, msg.chatId(), e.getMessage());
        }
    }

    /** 绑定会话当前是否有流在生成。 */
    private boolean isStreaming(String sessionId) {
        return hiMateService.activeStreams().stream()
                .anyMatch(m -> sessionId.equals(String.valueOf(m.get("sessionId"))));
    }

    /** 生成中任务的起始消息摘要（截 40 字），无则 null。 */
    private String activeUserMessage(String sessionId) {
        return hiMateService.activeStreams().stream()
                .filter(m -> sessionId.equals(String.valueOf(m.get("sessionId"))))
                .map(m -> String.valueOf(m.get("userMessage")))
                .findFirst()
                .map(s -> s.length() > 40 ? s.substring(0, 40) + "…" : s)
                .orElse(null);
    }

    /** 附件 fileType：图片固定 image（进视觉分支），文件取扩展名（无扩展名 bin，交给解析链路报错）。 */
    static String attachmentFileType(String msgType, String fileName) {
        if ("image".equals(msgType)) {
            return "image";
        }
        String ext = extensionOf(fileName);
        return ext.isEmpty() ? "bin" : ext;
    }

    /** 落盘扩展名：文件名的字母数字扩展（防注入，同 FileStorageService 口径）；图片默认 png，其余 bin。 */
    static String attachmentExtension(String fileName, String msgType) {
        String ext = extensionOf(fileName);
        if (!ext.isEmpty()) {
            return ext;
        }
        return "image".equals(msgType) ? "png" : "bin";
    }

    /** 纯附件消息（无文字）的默认提问：图片留空（视觉分支自带默认提问），文件请解析。 */
    static String defaultAttachmentPrompt(String msgType) {
        return "image".equals(msgType) ? "" : "请解析这个文件。";
    }

    private static String appendNote(String text, String note) {
        return text.isEmpty() ? note : text + "\n" + note;
    }

    /** 文件名字母数字扩展（防注入口径与 FileStorageService 一致）；无合法扩展名返回空串。 */
    private static String extensionOf(String fileName) {
        if (fileName == null) {
            return "";
        }
        String name = fileName.trim();
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) {
            return "";
        }
        String raw = name.substring(dot + 1).toLowerCase().trim();
        return raw.matches("[a-z0-9]{1,10}") ? raw : "";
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
            // 附件（PLAN-FEISHU-UPGRADE §二.7）：白名单过了才下载；落盘与本地上传同口径，
            // ChatRequest.filePath/fileType 复用既有视觉/文档链路，HiMateService 零改动
            String text = msg.text() == null ? "" : msg.text();
            String storedFile = null;
            String fileType = null;
            if (msg.fileKey() != null && !msg.fileKey().isBlank()) {
                byte[] bytes = feishuChannel.downloadResource(msg.messageId(), msg.fileKey(), msg.msgType());
                if (bytes == null) {
                    text = appendNote(text, "（附件下载失败：可能超过 25MB 或应用无「获取消息中的资源文件」权限）");
                } else {
                    try {
                        storedFile = storage.store(bytes, attachmentExtension(msg.fileName(), msg.msgType()));
                        fileType = attachmentFileType(msg.msgType(), msg.fileName());
                    } catch (Exception e) {
                        log.warn("渠道附件落盘失败: {}", e.getMessage());
                        text = appendNote(text, "（附件保存失败：" + e.getMessage() + "）");
                    }
                }
            }
            if (text.isBlank() && storedFile == null) {
                return;
            }
            if (text.isBlank()) {
                text = defaultAttachmentPrompt(msg.msgType());
            }
            boolean newBinding = bindings.resolve(msg.channelType(), msg.chatId()).isEmpty();
            String sessionId = bindings.resolve(msg.channelType(), msg.chatId())
                    .orElseGet(() -> {
                        String sid = UUID.randomUUID().toString();
                        bindings.bind(msg.channelType(), msg.chatId(), sid);
                        log.info("渠道新会话: type={} chat={} -> session={}", msg.channelType(), msg.chatId(), sid);
                        return sid;
                    });
            text = withScenePreamble(newBinding, text);
            ChatRequest request = new ChatRequest();
            request.setMessage(text);
            request.setSessionId(sessionId);
            if (storedFile != null) {
                request.setFilePath(storedFile);
                request.setFileType(fileType);
            }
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
            channels.sendReply(msg.channelType(), msg.chatId(), msg.messageId(), reply);
        } catch (Exception e) {
            log.warn("渠道消息派发失败: type={} chat={} {}", msg.channelType(), msg.chatId(), e.getMessage());
            try {
                channels.sendReply(msg.channelType(), msg.chatId(), msg.messageId(), "处理失败：" + e.getMessage());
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
