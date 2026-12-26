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
import top.dddpeter.himate.service.StreamCardObserver;
import top.dddpeter.himate.tools.FileStorageService;

import java.util.ArrayList;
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
    /** 渠道端 clientId（PLAN-MULTI-CLIENT-SESSION）：流发起与插话同身份过 owner 收口，
     *  浏览器窗口（各自 UUID）观看渠道流时插话被 NOT_OWNER 拒——观看端走普通发送排队。 */
    static final String CHANNEL_CLIENT_ID = "channel:feishu";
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
    /** 媒体直传（2026-12-12）：出站回复里的 /files/ 链接改飞书原生图片/文件通道送达 */
    private final FeishuMediaForwarder mediaForwarder;
    /** 审批回执（2026-12-25 确认退化方案）：用户回复「批准/拒绝」文本据此回执。 */
    private final top.dddpeter.himate.tools.ShellConfirmService confirmService;
    private final ThreadPoolExecutor executor;

    public ChannelInboundDispatcher(ChannelManager channels,
                                    ChannelBindingRegistry bindings,
                                    FeishuSettings feishuSettings,
                                    HiMateService hiMateService,
                                    FeishuChannel feishuChannel,
                                    FileStorageService storage,
                                    FeishuMediaForwarder mediaForwarder,
                                    top.dddpeter.himate.tools.ShellConfirmService confirmService) {
        this.channels = channels;
        this.bindings = bindings;
        this.feishuSettings = feishuSettings;
        this.hiMateService = hiMateService;
        this.feishuChannel = feishuChannel;
        this.storage = storage;
        this.mediaForwarder = mediaForwarder;
        this.confirmService = confirmService;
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
     * 场景注入块（新绑定会话首条渠道消息前置，对齐 Pi discordPrompt）。流式卡片口径：
     * 回复实时上卡（正文打字机 + 过程面板），最终回答仍需完整自洽；卡片不渲染 markdown 表格；
     * 超长自动截断+分段补发，无需刻意压缩。只注入一次落历史，后续消息裸文本。
     */
    static final String SCENE_PREAMBLE = "[本会话经飞书渠道远控：你的回复将以流式卡片实时展示，"
            + "正文逐字更新、思考与工具过程进折叠面板，最终回答需完整自洽；"
            + "请避免 markdown 表格（卡片不渲染）。可发「新会话」另起对话、「状态」查询进度、「停止」叫停当前任务。]";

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
     * 表就绪后（绑定表 {@code @Order(10)} 建表补列）启通道与补投递（评审修正 P1-D）：
     * 全程挪到后台守护线程——不阻塞启动；补投递（拉历史→标已见）完成后才启 WS，
     * 单线程串行消掉与实时事件的竞态窗口；seen-LRU 继续兜底 WS 重放。
     */
    @Override
    public void run(ApplicationArguments args) {
        Thread.ofPlatform().daemon().name("channel-catchup").start(() -> {
            try {
                catchUpMissed();
            } catch (Exception e) {
                log.warn("渠道补投递失败: {}", e.getMessage());
            }
            channels.startEnabled();
        });
    }

    @PreDestroy
    public void detach() {
        outbound.shutdownNow();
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

    @Override
    public void onMessage(InboundMessage msg) {
        // 白名单前置（评审 P1-1）：去重/入队/忙回复之前先判定——未授权消息零痕迹（不占队列、
        // 不回执、不加 Typing），避免任意人占满 8 槽队列误伤主人真消息
        if (!allowed(msg)) {
            log.info("渠道消息被白名单拦截: type={} chat={} sender={}",
                    msg.channelType(), msg.chatId(), msg.senderId());
            return;
        }
        // 频道命令内联执行（对齐 Pi：stop 必须能打断进行中的 turn，绝不排队）。
        // 线程纪律不破：cancelStream/activeStreams 是内存级快操作，回执发送走出站线程池；
        // 真正进聊天链路的活仍然只在下方有界池里干。
        String command = parseCommand(msg.text());
        if (command != null) {
            executeCommand(msg, command);
            return;
        }
        if (!markSeen(msg.messageId())) {
            log.debug("渠道重复消息跳过: id={}", msg.messageId());
            return;
        }
        try {
            executor.execute(() -> dispatch(msg));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            sendOutbound(() -> channels.sendReply(msg.channelType(), msg.chatId(), msg.messageId(),
                    "忙：已有任务在处理，稍后再发。"));
        }
    }

    /**
     * 出站单线程池（评审 P1-6）：命令回执/忙回复不占 WS 回调线程——
     * 限流退避会在发送线程睡 1.5s，睡在 SDK 回调执行器上会拖延后续所有事件分发。
     */
    private final ThreadPoolExecutor outbound = new ThreadPoolExecutor(1, 1, 60, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(16),
            r -> {
                Thread t = new Thread(r, "channel-outbound");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.AbortPolicy());

    /** 出站发送（WS 回调线程安全：排队到出站线程；队满放弃并留日志）。 */
    private void sendOutbound(Runnable task) {
        try {
            outbound.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            log.warn("出站队列满，放弃回执: {}", e.getMessage());
        }
    }

    /**
     * 启动补投递（PLAN-FEISHU-UPGRADE §二.4，对齐 Pi catchUp）：逐绑定按游标拉历史，
     * 合格消息合成一批投给绑定会话。单绑定失败只跳过自身。
     */
    /** 补投递参与资格（2026-12-10 Task 4）：仅 p2p；chat_type 列为本批次新增，旧行为 null——
     * null 视为 p2p 参与补投递，否则历史绑定被永久跳过且不自愈（2026-12-10 评审 P1）。 */
    static boolean catchUpEligible(String chatType) {
        return chatType == null || "p2p".equals(chatType);
    }

    void catchUpMissed() {
        for (Map<String, Object> row : bindings.list()) {
            if (!FeishuChannel.TYPE.equals(String.valueOf(row.get("channel_type")))) {
                continue;
            }
            Object chatType = row.get("chat_type");
            if (!catchUpEligible(chatType == null ? null : String.valueOf(chatType))) {
                log.debug("渠道补投递跳过非p2p绑定: chat={}", row.get("chat_id"));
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
        if (cursor == null) {
            // 首次补投递基线（评审修正 P0-C）：绑定是旧版本建的、无游标——若从 0 拉全量历史
            // 会把几个月的聊天灌进一个输入。锚定最新一条为游标，从现在起只补增量。
            List<FeishuChannel.HistoryMessage> latest = feishuChannel.listLatest(chatId);
            if (!latest.isEmpty()) {
                FeishuChannel.HistoryMessage newest = latest.get(0);
                bindings.setCursor(FeishuChannel.TYPE, chatId, newest.messageId(), newest.createTimeMs());
                log.info("渠道补投递基线锚定: chat={} -> {}", chatId, newest.messageId());
            }
            return;
        }
        long from = cursor.time();
        String cursorId = cursor.messageId();
        List<FeishuChannel.HistoryMessage> history = feishuChannel.listMessages(
                chatId, from, System.currentTimeMillis() + 60_000L);
        // 严格下界（评审 P0-2③）：接口按秒过滤（P0-1 修复后），同秒内可能连游标带新消息一起回来——
        // ms 级比较 + 游标 id 例外，防重启后同秒消息反复重投
        List<FeishuChannel.HistoryMessage> candidates = history.stream()
                .filter(m -> m.createTimeMs() > from
                        || (m.createTimeMs() == from && !m.messageId().equals(cursorId)))
                .filter(ChannelInboundDispatcher::catchUpHasContent)
                .filter(m -> parseCommand(m.text()) == null) // 命令是过期即弃的（对齐 Pi），不触发也不进批
                .toList();
        // 原子判重入批（评审 P1-5）：markSeen 返回 false 即被 WS 实时事件抢先派发，剔除出批
        List<FeishuChannel.HistoryMessage> missed = new ArrayList<>();
        for (FeishuChannel.HistoryMessage m : candidates) {
            if (markSeen(m.messageId())) {
                missed.add(m);
            }
        }
        if (missed.isEmpty()) {
            return;
        }
        // 附件消息与文本消息分轨（2026-12-13 补投递 pptx 事故修复）：
        // 文本消息照旧合成批；附件消息独立派发（单条信封挂不了多条消息的附件，且
        // InboundMessage.text 为空时 dispatch 侧 defaultAttachmentPrompt 已有兜底）
        List<FeishuChannel.HistoryMessage> textMsgs = new ArrayList<>();
        for (FeishuChannel.HistoryMessage m : missed) {
            List<ChannelAttachment> atts = attachmentsOf(m);
            if (atts.isEmpty()) {
                textMsgs.add(m);
                continue;
            }
            dispatchCatchUpAttachment(m, atts, chatId);
        }
        if (textMsgs.isEmpty()) {
            return;
        }
        String batch = buildCatchUpBatch(textMsgs);
        FeishuChannel.HistoryMessage trigger = textMsgs.get(textMsgs.size() - 1);
        InboundMessage inbound = new InboundMessage(FeishuChannel.TYPE, chatId, "p2p",
                trigger.senderId(), batch, true, trigger.createTimeMs(), trigger.messageId(),
                null, null);
        if (!allowed(inbound)) {
            log.info("渠道补投递被白名单拦截: chat={}", chatId);
            return;
        }
        log.info("渠道补投递: chat={} 新增 {} 条", chatId, textMsgs.size());
        try {
            // 游标由 dispatch 内部推进（实时/补投递共用同一推进点，避免双写口径漂移）
            executor.execute(() -> dispatch(inbound));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            log.warn("渠道补投递被忙队列拒绝（跳过，等下轮触发）: chat={}", chatId);
        }
    }

    /** 补投递候选判定：有正文文本，或有可提取的附件（附件消息 text 经 extractText 已为空）。 */
    static boolean catchUpHasContent(FeishuChannel.HistoryMessage m) {
        boolean hasText = m.text() != null && !m.text().isBlank();
        return hasText || !attachmentsOf(m).isEmpty();
    }

    /** 附件提取空安全包装：msgType/content 缺失（旧数据）时返回空列表。 */
    static List<ChannelAttachment> attachmentsOf(FeishuChannel.HistoryMessage m) {
        if (m.msgType() == null || m.content() == null || m.content().isBlank()) {
            return List.of();
        }
        try {
            return FeishuChannel.extractAttachments(m.msgType(), m.content(), 0);
        } catch (Exception e) {
            log.warn("补投递附件解析失败: msg={} type={}", m.messageId(), m.msgType());
            return List.of();
        }
    }

    /** 补投递附件消息独立派发：text 取原文（附件消息为空串），附件与 msgType 齐备。 */
    private void dispatchCatchUpAttachment(FeishuChannel.HistoryMessage m,
                                           List<ChannelAttachment> atts, String chatId) {
        InboundMessage inbound = new InboundMessage(FeishuChannel.TYPE, chatId, "p2p",
                m.senderId(), m.text(), true, m.createTimeMs(), m.messageId(),
                m.msgType(), atts);
        if (!allowed(inbound)) {
            log.info("渠道补投递附件被白名单拦截: chat={} msg={}", chatId, m.messageId());
            return;
        }
        log.info("渠道补投递附件消息: chat={} msg={} type={} atts={}",
                chatId, m.messageId(), m.msgType(), atts.size());
        try {
            executor.execute(() -> dispatch(inbound));
        } catch (java.util.concurrent.RejectedExecutionException e) {
            log.warn("渠道补投递附件被忙队列拒绝（跳过，等下轮触发）: chat={} msg={}",
                    chatId, m.messageId());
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
            case "new", "新会话" -> "new";
            default -> null;
        };
    }

    /** 频道命令（快操作，WS 回调线程内联）：stop 映射 {@link HiMateService#cancelStream}；new 解绑当前绑定，下一条消息建新会话。 */
    private void executeCommand(InboundMessage msg, String command) {
        try {
            String sessionId = bindings.resolve(msg.channelType(), msg.chatId()).orElse(null);
            boolean streaming = sessionId != null && isStreaming(sessionId);
            String reply;
            switch (command) {
                case "stop" -> {
                    if (!streaming) {
                        reply = "当前没有正在生成的任务。";
                    } else {
                        hiMateService.cancelStream(sessionId);
                        // 已叫停过的流（余热收尾期）重复取消：给用户与「首次停止」不同的确认文案，
                        // 表明这条流已在加速掐断（StopSignalRegistry/LlmStreamCancellation 均幂等）
                        reply = activeUserMessageStopped(sessionId)
                                ? "任务已再次叫停：正在加速收尾，旧卡片马上停止。"
                                : "已叫停当前任务。";
                    }
                }
                case "new" -> {
                    if (sessionId == null) {
                        reply = "尚未绑定会话：发任意消息即自动创建。";
                    } else if (streaming) {
                        // 生成中不解绑：解绑后「停止」命令将够不到旧会话的流（绑定是命令寻址的唯一途径）
                        reply = "任务生成中：先发「停止」叫停，或等它完成后再新建会话。";
                    } else if (bindings.unbind(msg.channelType(), msg.chatId())) {
                        reply = "已新建会话，下一条消息开始新对话（原会话保留，可在 HiMate 本地窗口回看）。";
                        log.info("渠道新建会话: chat={} 原会话={}", msg.chatId(), sessionId);
                    } else {
                        reply = "新建会话失败（绑定不存在），重试或直接发消息。";
                    }
                }
                default -> {
                    if (sessionId == null) {
                        reply = "尚未绑定会话：发任意消息即自动创建。";
                    } else if (streaming) {
                        String head = activeUserMessage(sessionId);
                        reply = "生成中：" + (head == null ? "（任务摘要获取失败）" : head);
                    } else {
                        reply = "空闲（会话 " + sessionId.substring(0, Math.min(8, sessionId.length())) + "）";
                    }
                }
            }
            sendOutbound(() -> channels.sendText(msg.channelType(), msg.chatId(), reply));
        } catch (Exception e) {
            // 命令失败只留日志（多为瞬时发送失败），不影响后续消息
            log.warn("渠道命令执行失败: cmd={} chat={} {}", command, msg.chatId(), e.getMessage());
        }
    }

    /** 绑定会话当前是否有流在生成（含已叫停的余热流）。
     *  含余热的原因（2026-12-09 飞书反馈）：cancelStream 后流进入收尾期（工具边界自杀/看门狗兑底），
     *  期间用户再发「停止」，若只查不含余热的列表会误报「当前没有正在生成的任务」——
     *  而飞书侧旧卡片仍在转（封卡异步），用户感知就是「停止失灵」。余热期重复 cancel 幂等无害
     *  （StopSignalRegistry.stop 幂等刷新时刻、LlmStreamCancellation.cancel 幂等关流），还能加速掐断。 */
    private boolean isStreaming(String sessionId) {
        return hiMateService.activeStreams(true).stream()
                .anyMatch(m -> sessionId.equals(String.valueOf(m.get("sessionId"))));
    }

    /** 插话准入判定：不含已叫停余热流（2026-12-10 评审 P2）——余热期 isStreaming(true) 为真但
     *  interject 必返 NO_ACTIVE_STREAM，落回完整回合会撞余热锁进 busy/pending 而非插话。
     *  改为余热期直接不尝试插话，消息走完整回合由 blockedByStopped 自动排队接管；
     *  闸门关闭的收尾竞态窗口极窄，NO_ACTIVE_STREAM 落回完整回合仍是安全兜底。 */
    private boolean isStreamingActive(String sessionId) {
        return hiMateService.activeStreams(false).stream()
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

    /** 该会话的流是否已处于「用户已叫停」余热态（isStreaming 含余热后的二次细分，供停止回执文案）。 */
    private boolean activeUserMessageStopped(String sessionId) {
        return hiMateService.activeStreams(true).stream()
                .filter(m -> sessionId.equals(String.valueOf(m.get("sessionId"))))
                .anyMatch(m -> Boolean.TRUE.equals(m.get("stopped")));
    }

    /** 单消息附件处理上限（与服务端 HiMateController.MAX_ATTACHMENTS_PER_REQUEST 一致）。 */
    static final int MAX_ATTACHMENTS_PER_MESSAGE = 8;

    /**
     * 附件下载门槛（DESIGN-FEISHU-ATTACHMENTS §3.3 D6）：私聊恒下载；群聊仅 @机器人时下载——
     * 避免大群被动文件刷爆磁盘与 token。只拦附件，不拦文本消息。
     */
    static boolean shouldDownloadAttachments(String chatType, boolean mentionMe) {
        return "p2p".equals(chatType) || mentionMe;
    }

    /**
     * 附件失败提示文案（按原因分级，DESIGN-FEISHU-ATTACHMENTS §3.2 D8）：
     * 超限 / 下载失败 / 类型不支持 / 落盘失败给用户不同的可执行提示。
     */
    static String attachmentNote(AttachmentDownloadResult result) {
        if (result == null || result.ok()) {
            return "";
        }
        return switch (result.reason()) {
            case TOO_LARGE -> "（附件超过 25MB 未下载：" + noteName(result.fileName()) + "）";
            case DOWNLOAD_FAILED -> "（附件下载失败：飞书应用缺少「获取消息中的资源文件」权限，或资源已失效）";
            case UNSUPPORTED_TYPE -> "（附件类型不支持：" + noteName(result.fileName()) + "）";
            case SAVE_FAILED -> "（附件保存失败：" + (result.detail() == null ? "未知原因" : result.detail()) + "）";
            case OK -> "";
        };
    }

    /** 提示语里的附件名（无名时给个泛称，不出现 null 字样）。 */
    private static String noteName(String name) {
        return name == null || name.isBlank() ? "附件" : name;
    }

    /** 附件总数上限截断（超限保留前 N 个；省略情况由调用方在正文里说明，不静默丢弃）。 */
    static List<ChannelAttachment> limitAttachments(List<ChannelAttachment> attachments) {
        if (attachments == null || attachments.size() <= MAX_ATTACHMENTS_PER_MESSAGE) {
            return attachments == null ? List.of() : attachments;
        }
        return List.copyOf(attachments.subList(0, MAX_ATTACHMENTS_PER_MESSAGE));
    }

    /** 附件展示名：优先消息里的原名，其次下载响应头回填的名，都没有就用落盘名兜底。 */
    private static String displayName(ChannelAttachment att, AttachmentDownloadResult res) {
        if (att != null && att.fileName() != null && !att.fileName().isBlank()) {
            return att.fileName();
        }
        if (res != null && res.fileName() != null && !res.fileName().isBlank()) {
            return res.fileName();
        }
        return att == null ? "附件" : "附件" + (att.index() + 1);
    }

    /** 嗅探出的 MIME 是否是图片（DESIGN §2.3 D5 的分流依据，不信文件名与 msgType）。 */
    private static boolean isImageMime(String mime) {
        return mime != null && mime.startsWith("image/");
    }

    /** 嗅探出的 MIME 是否是音频。 */
    private static boolean isAudioMime(String mime) {
        return mime != null && mime.startsWith("audio/");
    }

    /** 嗅探出的 MIME 是否是视频。 */
    private static boolean isVideoMime(String mime) {
        return mime != null && mime.startsWith("video/");
    }

    /**
     * 附件分类：优先按嗅探出的 MIME 定类别（isImageMime/isAudioMime/isVideoMime），
     * 嗅探不出时回退到飞书 msgType；都不确定时归为 "file"（普通文件）。
     * 返回值固定为 image / audio / video / file，供下游 helper 按类分流路径标签。
     */
    private static String resolveAttachmentType(String mime, String msgType) {
        if (isImageMime(mime)) {
            return "image";
        }
        if (isAudioMime(mime)) {
            return "audio";
        }
        if (isVideoMime(mime)) {
            return "video";
        }
        // 嗅探无结果时回退 msgType（飞书在语音/视频消息上 msgType 明确）
        if (mime == null || mime.isEmpty()) {
            if ("image".equals(msgType)) {
                return "image";
            }
            if ("audio".equals(msgType)) {
                return "audio";
            }
            if ("media".equals(msgType)) {
                return "video";
            }
        }
        return "file";
    }

    /** 纯附件消息（无文字）的默认提问：图片留空（视觉分支自带默认提问），其余请解析。 */
    static String defaultAttachmentPrompt(String msgType) {
        return "image".equals(msgType) ? "" : "请解析这个文件。";
    }

    private static String appendNote(String text, String note) {
        return text.isEmpty() ? note : text + "\n" + note;
    }

    /**
     * 确认回复词 → TRUE=批准 / FALSE=拒绝 / null=不是确认回复。
     * 整条消息（去首尾空白、去斜杠前缀、小写）严格等于确认词才命中，含前后文的不算。
     */
    static Boolean parseConfirmReply(String text) {
        if (text == null) {
            return null;
        }
        String t = text.strip().toLowerCase();
        if (t.startsWith("/")) {
            t = t.substring(1).strip();
        }
        return switch (t) {
            case "批准", "同意", "允许", "approve", "allow", "yes", "y" -> Boolean.TRUE;
            case "拒绝", "否决", "不同意", "reject", "deny", "no", "n" -> Boolean.FALSE;
            default -> null;
        };
    }

    /**
     * 确认回复能否回执：操作者必须在 allowedSenderIds 白名单内（与入站消息同口径）。
     * <p>空白名单只放行单聊——入站规则是「空白名单放行 @我 的群消息」（2026-12-10 定案），
     * 若此处也放行，等于群里任何人 @机器人 发「批准」就能批准 gitCommit 等危险操作。
     * 文本消息带 chatType，可据此区分单聊/群聊（卡片回调拿不到 chatType，只能一律拒绝）。
     */
    static boolean confirmReplyAllowed(String senderId, String chatType, Set<String> allowedSenderIds) {
        if (allowedSenderIds == null || allowedSenderIds.isEmpty()) {
            return "p2p".equals(chatType);
        }
        return senderId != null && allowedSenderIds.contains(senderId.toLowerCase());
    }

    /** 该消息所属会话是否有待回执的确认项（无绑定会话视为无）。 */
    private boolean hasPendingConfirm(InboundMessage msg) {
        String sessionId = bindings.resolve(msg.channelType(), msg.chatId()).orElse(null);
        return sessionId != null && !confirmService.pendingFor(sessionId).isEmpty();
    }

    /**
     * 文本回执确认项（2026-12-25 确认退化方案）：回执该会话最早的待确认项
     * （pendingFor 已按 createdAt 升序），settle 成功才刷卡片提示行为结果文本。
     * 2026-12-26 项 3：回复带命令摘要（用户批的是哪条要看得见）；该会话还有
     * 待确认项时追加「还有 N 条待确认」。
     */
    private void handleConfirmReply(InboundMessage msg, boolean approve) {
        try {
            String sessionId = bindings.resolve(msg.channelType(), msg.chatId()).orElse(null);
            var pendings = sessionId == null ? List.<Map<String, Object>>of() : confirmService.pendingFor(sessionId);
            if (pendings.isEmpty()) {
                sendOutbound(() -> channels.sendText(msg.channelType(), msg.chatId(),
                        "当前没有待确认的操作，直接说事就行。"));
                return;
            }
            Map<String, Object> target = pendings.get(0);
            String id = String.valueOf(target.get("id"));
            boolean settled = confirmService.settle(id, approve);
            String verb = approve ? "批准" : "拒绝";
            String baseReply = settled ? ("✓ 已" + verb + "：" + summarizeConfirmCommand(target))
                    : "该确认项已失效（可能已超时被自动拒绝）。";
            String suffix = settled && pendings.size() > 1
                    ? "\n还有 " + (pendings.size() - 1) + " 条待确认，继续回复「批准」或「拒绝」逐条处理。" : "";
            final String settledReply = baseReply + suffix;
            log.info("飞书文本确认回执: chat={} sessionId={} confirmId={} approve={} settled={}",
                    msg.chatId(), sessionId, id, approve, settled);
            sendOutbound(() -> channels.sendText(msg.channelType(), msg.chatId(), settledReply));
            // settle 失败（已超时）不能刷成「已批准」——卡面会与实际结果不一致
            if (settled) {
                feishuChannel.settleCardByChatId(msg.chatId(), approve);
            }
        } catch (Exception e) {
            log.warn("飞书文本确认回执失败: chat={} {}", msg.chatId(), e.getMessage());
        } finally {
            advanceCursor(msg); // 已消费，推进游标防重启补投递重放
        }
    }

    /** 确认项命令摘要（截 60 字）：文本回执里让用户看懂批的是哪条命令。 */
    private static String summarizeConfirmCommand(Map<String, Object> confirm) {
        Object command = confirm.get("command");
        String text = command == null ? String.valueOf(confirm.get("description")) : String.valueOf(command);
        text = text.replaceAll("\\s+", " ").trim();
        if (text.isEmpty()) {
            return "（无命令描述）";
        }
        return text.length() > 60 ? text.substring(0, 60) + "…" : text;
    }

    private void dispatch(InboundMessage msg) {
        // 白名单已由 onMessage/catchUpOne 前置判定，此处不必再查。
        // 「正在处理」反馈：用户原消息加 Typing 表情回应（飞书无原生 typing API 的通行模拟方案）
        String typingReactionId = feishuChannel.addTypingReaction(msg.messageId());
        try {
            // 确认回复拦截（2026-12-25 退化方案）：卡片确认改为回复「批准/拒绝」文本。
            // 必须先查有待确认项再拦截——否则用户正常聊天里的「好的/yes/no」会被吞掉，
            // 模型收不到这条消息
            Boolean confirmReply = parseConfirmReply(msg.text());
            if (confirmReply != null && hasPendingConfirm(msg)) {
                if (!confirmReplyAllowed(msg.senderId(), msg.chatType(),
                        lower(feishuSettings.current().allowedSenderIds()))) {
                    log.warn("飞书文本确认回执被白名单拦截: chat={} chatType={}", msg.chatId(), msg.chatType());
                    sendOutbound(() -> channels.sendText(msg.channelType(), msg.chatId(),
                            "你的飞书账号不在确认白名单内，无法批准或拒绝操作。"));
                    advanceCursor(msg);
                    return;
                }
                feishuChannel.removeTypingReaction(msg.messageId(), typingReactionId);
                handleConfirmReply(msg, confirmReply);
                return;
            }
            // 附件（DESIGN-FEISHU-ATTACHMENTS §三）：一条消息的多个附件全部进模型——
            // 逐个下载 → MIME 嗅探 → 保留原名落盘 → 组装 ChatRequest.attachments（不新增请求字段）
            String text = msg.text() == null ? "" : msg.text();
            List<ChatRequest.Attachment> collected = new ArrayList<>();
            List<ChannelAttachment> all = msg.attachments() == null ? List.of() : msg.attachments();
            List<ChannelAttachment> attachments = limitAttachments(all);
            if (all.size() > attachments.size()) {
                // 超出上限的部分必须让用户知道，不能静默丢弃
                text = appendNote(text, "（本次仅处理前 " + MAX_ATTACHMENTS_PER_MESSAGE + " 个附件，其余 "
                        + (all.size() - attachments.size()) + " 个已省略）");
            }
            if (!attachments.isEmpty()) {
                if (!shouldDownloadAttachments(msg.chatType(), msg.mentionMe())) {
                    text = appendNote(text, "（群聊中请 @机器人 以发送附件）");
                } else {
                    for (ChannelAttachment att : attachments) {
                        AttachmentDownloadResult res = feishuChannel.downloadResource(
                                msg.messageId(), att.resourceKey(), att.msgType(), att.fileName());
                        if (!res.ok()) {
                            text = appendNote(text, attachmentNote(res));
                            continue;
                        }
                        String mime = AttachmentMime.sniff(res.data());
                        // 可执行文件/脚本一律拒收（DESIGN §3.4）：判据是原始文件名扩展名 + 内容嗅探，
                        // 不能查 resolveExtension 的结果——它已把黑名单扩展名过滤成 bin，事后查不中
                        if (AttachmentMime.isBlockedFile(att.fileName(), res.data())) {
                            text = appendNote(text, "（附件类型不支持：" + displayName(att, res) + "）");
                            continue;
                        }
                        String ext = AttachmentMime.resolveExtension(att.fileName(), res.data());
                        String name = displayName(att, res);
                        try {
                            String stored = storage.storeWithName(res.data(), ext, name);
                            ChatRequest.Attachment a = new ChatRequest.Attachment();
                            a.setName(name);
                            a.setPath(stored);
                            // 分类分流（DESIGN §2.3 D5 + V2）：按嗅探出的 MIME 判类别——
                            // 名为 .jpg 实为 PDF 的伪装文件不能进视觉分支；嗅探不出才回退 msgType
                            a.setType(resolveAttachmentType(mime, att.msgType()));
                            collected.add(a);
                        } catch (Exception e) {
                            log.warn("渠道附件落盘失败: {}", e.getMessage());
                            text = appendNote(text, attachmentNote(
                                    AttachmentDownloadResult.saveFailed(name, e.getMessage())));
                        }
                    }
                }
            }
            if (text.isBlank() && collected.isEmpty()) {
                return;
            }
            boolean hasDocument = collected.stream().anyMatch(a -> !"image".equals(a.getType()));
            if (text.isBlank() && hasDocument) {
                text = defaultAttachmentPrompt("file");
            }
            boolean newBinding = bindings.resolve(msg.channelType(), msg.chatId()).isEmpty();
            String sessionId = resolveOrCreate(msg);
            text = withScenePreamble(newBinding, text);
            // 生成中插话（对齐桌面端 send 语义：不打断，注入活跃流，模型下一轮看到）：
            // 仅纯文本入站走插话；带附件/文件仍走完整回合（视觉/文档链路需要工具，插话通道不带）
            if (isStreamingActive(sessionId) && attachments.isEmpty()) {
                boolean injected = hiMateService.interject(sessionId, text, CHANNEL_CLIENT_ID)
                        .getOrDefault("ok", false) == Boolean.TRUE;
                if (injected) {
                    // 旧卡面板推「已插话」标记行（不建新卡——对齐桌面「气泡带已插话标记」）
                    hiMateService.notifyObserverInterjection(sessionId, text);
                    log.info("渠道插话已注入活跃流: chat={} sessionId={} len={}", msg.chatId(), sessionId, text.length());
                    advanceCursor(msg); // 消息已消费进活跃流，推进游标防重启补投递重放
                    return;
                }
                // 注入失败（NO_ACTIVE_STREAM=流刚好收尾 / 幽灵余热流）：落回下方完整回合路径
            }
            ChatRequest request = new ChatRequest();
            request.setMessage(text);
            request.setSessionId(sessionId);
            if (!collected.isEmpty()) {
                // 多附件列表（DESIGN §2.3 D1）：复用既有 ChatRequest.attachments，不新增请求字段
                request.setAttachments(collected);
            }
            // 流式卡片路径（PLAN-FEISHU-STREAMING-CARD §3.1）：卡片取代收尾全文回复，
            // 游标推进由 onDone 在封卡后执行；建卡失败/配置关闭 → 同步路径（现状行为）
            if (useStreamingCard(msg)) {
                if (startStreamedTurn(msg, request, typingReactionId)) {
                    return;
                }
                // 建卡失败：落到下方同步路径（Typing 反应保留，由同步收尾删除）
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
            // 媒体直传（2026-12-12）：/files/ 链接飞书侧不可达——剥离替换为注记，正文先发，
            // 媒体随后经原生图片/文件通道送达（引用触发消息）。已在渠道派发线程池内，可同步走网络
            if (FeishuChannel.TYPE.equals(msg.channelType())) {
                FeishuMediaForwarder.StripResult stripped = mediaForwarder.strip(reply);
                channels.sendReply(msg.channelType(), msg.chatId(), msg.messageId(), stripped.text());
                mediaForwarder.sendRefs(stripped.refs(), msg.chatId(), msg.messageId());
            } else {
                channels.sendReply(msg.channelType(), msg.chatId(), msg.messageId(), reply);
            }
            advanceCursor(msg);
        } catch (Exception e) {
            log.warn("渠道消息派发失败: type={} chat={} {}", msg.channelType(), msg.chatId(), e.getMessage());
            try {
                channels.sendReply(msg.channelType(), msg.chatId(), msg.messageId(), "处理失败：" + e.getMessage());
            } catch (Exception ignore) {
                // 回执失败只留日志
            }
            // 处理失败也推进游标：失败的批次重投无益（对齐 Pi「投递即记录」口径），失败原因已回执给用户
            advanceCursor(msg);
        } finally {
            feishuChannel.removeTypingReaction(msg.messageId(), typingReactionId);
        }
    }

    /** 流式卡片开关：配置开启且为飞书通道（dispatch 当前仅飞书入站，防御性校验）。 */
    private boolean useStreamingCard(InboundMessage msg) {
        return streamingCardEnabled(feishuSettings.current(), msg.channelType());
    }

    /** 流式开关纯函数（包可见供单测，PLAN-FEISHU-STREAMING-CARD 批次 D）。 */
    static boolean streamingCardEnabled(FeishuSettings.Config cfg, String channelType) {
        return cfg.streamingEnabled() && FeishuChannel.TYPE.equals(channelType);
    }

    /**
     * 流式回合启动（评审 P0-1 修订）：建卡 → 建卡成功即删 Typing（卡片取代进度指示）→
     * 交给 chatStreamObserved（异步，dispatch 立即返回）。游标推进由 onDone 在封卡后执行
     * （streamer executor 线程内），<b>绝不在 dispatch 线程同步推进</b>。
     *
     * @return true=流式路径已接管；false=建卡失败，调用方降级同步路径
     */
    private boolean startStreamedTurn(InboundMessage msg, ChatRequest request, String typingReactionId) {
        // onDone：封卡完成后推进游标（含 Typing 双删兜底，幂等无害）。
        // 同时注销活跃卡片登记（确认按钮回调按 chatId 反查，封卡后必须摘掉防泄漏）
        final FeishuCardStreamer[] streamerRef = new FeishuCardStreamer[1];
        Runnable onDone = () -> {
            if (streamerRef[0] != null) {
                feishuChannel.unregisterStreamer(msg.chatId(), streamerRef[0]);
            }
            feishuChannel.removeTypingReaction(msg.messageId(), typingReactionId);
            advanceCursor(msg);
        };
        FeishuCardStreamer streamer = FeishuCardStreamer.tryCreate(
                feishuChannel, msg.chatId(), msg.messageId(), onDone);
        if (streamer == null) {
            return false;
        }
        streamerRef[0] = streamer;
        feishuChannel.registerStreamer(msg.chatId(), streamer);
        feishuChannel.removeTypingReaction(msg.messageId(), typingReactionId);
        try {
            hiMateService.chatStreamObserved(request, mediaAware(streamer, msg), CHANNEL_CLIENT_ID);
        } catch (RuntimeException e) {
            // chatStreamObserved 内部已兜底 onFinal(INTERNAL)；此处防御（如 ensureSession 失败）
            log.warn("渠道流式回合同步异常: chat={} {}", msg.chatId(), e.getMessage());
            streamer.onFinal(null, "INTERNAL", String.valueOf(e.getMessage()));
        }
        return true;
    }

    /**
     * 媒体直传观察者包装（2026-12-12）：onFinal 里快剥离正文中的 {@code /files/} 链接
     * （strip 纯本地无网络）后立即委托封卡，上传发送丢后台虚拟线程——上传的网络往返
     * 不占 token 回调线程（StreamCardObserver 契约），媒体消息在卡片封死后到达。
     * 其余回调全部直通 delegate，不改变卡片行为。
     */
    private StreamCardObserver mediaAware(StreamCardObserver delegate, InboundMessage msg) {
        return new StreamCardObserver() {
            @Override
            public void onToken(String token) {
                delegate.onToken(token);
            }

            @Override
            public void onThinking(String text) {
                delegate.onThinking(text);
            }

            @Override
            public void onBeforeTool() {
                delegate.onBeforeTool();
            }

            @Override
            public void onToolCall(String id, String name, String args, int round) {
                delegate.onToolCall(id, name, args, round);
            }

            @Override
            public void onToolResult(String id, String name, String output, Long durationMs) {
                delegate.onToolResult(id, name, output, durationMs);
            }

            @Override
            public void onRound(int round) {
                delegate.onRound(round);
            }

            @Override
            public void onCompaction(String phase, int messageCount, int estTokens) {
                delegate.onCompaction(phase, messageCount, estTokens);
            }

            @Override
            public void onInterjection(String text) {
                delegate.onInterjection(text);
            }

            @Override
            public void onUsage(java.util.Map<String, Object> usage) {
                delegate.onUsage(usage);
            }

            @Override
            public void onConfirmRequired(String confirmId, String description, String kind) {
                delegate.onConfirmRequired(confirmId, description, kind);
            }

            @Override
            public void onFinal(String fullText, String errorCode, String errorMessage) {
                if (fullText == null) {
                    delegate.onFinal(null, errorCode, errorMessage);
                    return;
                }
                FeishuMediaForwarder.StripResult stripped = mediaForwarder.strip(fullText);
                delegate.onFinal(stripped.text(), errorCode, errorMessage);
                if (!stripped.refs().isEmpty()) {
                    // capture 需终态变量：refs 取到 final 局部再进 lambda（2026-12-12 编译修正）
                    List<FeishuMediaForwarder.MediaRef> toSend = stripped.refs();
                    Thread.ofVirtual().start(() ->
                            mediaForwarder.sendRefs(toSend, msg.chatId(), msg.messageId()));
                }
            }
        };
    }

    /** 推进补投递游标（实时与补投递共用；重启后补投递只看游标之后，不重放已处理会话）。 */
    private void advanceCursor(InboundMessage msg) {
        try {
            bindings.setCursor(msg.channelType(), msg.chatId(), msg.messageId(), msg.ts());
        } catch (Exception e) {
            log.warn("补投递游标推进失败（重启后该批可能重投）: chat={} {}", msg.chatId(), e.getMessage());
        }
    }

    /** 锁内的 resolve+bind（评审修正：2 线程池下同 chat 并发首条消息不再建出双会话）。 */
    private synchronized String resolveOrCreate(InboundMessage msg) {
        return bindings.resolve(msg.channelType(), msg.chatId())
                .orElseGet(() -> {
                    String sid = UUID.randomUUID().toString();
                    bindings.bind(msg.channelType(), msg.chatId(), msg.chatType(), sid);
                    log.info("渠道新会话: type={} chat={} chatType={} -> session={}",
                            msg.channelType(), msg.chatId(), msg.chatType(), sid);
                    return sid;
                });
    }

    /**
     * 白名单（个人代理口径 2026-12-08：p2p 空 = 全允许，主人自己填名单时才收紧）。
     * 群聊四门（2026-12-10-feishu-group-mention）：开关开 + 被@ + chat 白名单命中才放行。
     */
    private boolean allowed(InboundMessage msg) {
        return allowed(feishuSettings.current(), msg);
    }

    /** 白名单纯函数（包可见供单测）；sender/chat 判空，null 按不匹配处理。 */
    static boolean allowed(FeishuSettings.Config cfg, InboundMessage msg) {
        boolean p2p = "p2p".equals(msg.chatType());
        boolean group = "group".equals(msg.chatType());
        if (!p2p && !(group && msg.mentionMe() && cfg.groupMentionEnabled())) {
            return false;
        }
        Set<String> senders = lower(cfg.allowedSenderIds());
        Set<String> chats = lower(cfg.allowedChatIds());
        // 群聊空白名单放行：@我（groupMention）仍是门槛（2026-12-10 用户拍板「开放一些」，原 fail-closed 拦死全部群消息）
        String sender = msg.senderId() == null ? "" : msg.senderId().toLowerCase();
        String chat = msg.chatId() == null ? "" : msg.chatId().toLowerCase();
        boolean senderOk = senders.isEmpty() || senders.contains(sender);
        boolean chatOk = chats.isEmpty() || chats.contains(chat);
        return senderOk && chatOk;
    }

    private static Set<String> lower(List<String> list) {
        return list == null ? Set.of()
                : list.stream().map(s -> s.trim().toLowerCase()).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
    }
}
