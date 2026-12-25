package top.dddpeter.himate.channel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lark.oapi.core.response.BaseResponse;
import com.lark.oapi.event.EventDispatcher;
import com.lark.oapi.event.cardcallback.model.P2CardActionTrigger;
import com.lark.oapi.event.cardcallback.model.P2CardActionTriggerResponse;
import com.lark.oapi.service.cardkit.v1.model.Card;
import com.lark.oapi.service.cardkit.v1.model.ContentCardElementReq;
import com.lark.oapi.service.cardkit.v1.model.ContentCardElementReqBody;
import com.lark.oapi.service.cardkit.v1.model.ContentCardElementResp;
import com.lark.oapi.service.cardkit.v1.model.CreateCardReq;
import com.lark.oapi.service.cardkit.v1.model.CreateCardReqBody;
import com.lark.oapi.service.cardkit.v1.model.CreateCardResp;
import com.lark.oapi.service.cardkit.v1.model.SettingsCardReq;
import com.lark.oapi.service.cardkit.v1.model.SettingsCardReqBody;
import com.lark.oapi.service.cardkit.v1.model.SettingsCardResp;
import com.lark.oapi.service.cardkit.v1.model.UpdateCardReq;
import com.lark.oapi.service.cardkit.v1.model.UpdateCardReqBody;
import com.lark.oapi.service.cardkit.v1.model.UpdateCardResp;
import com.lark.oapi.service.im.ImService;
import com.lark.oapi.service.im.v1.model.CreateFileReq;
import com.lark.oapi.service.im.v1.model.CreateFileReqBody;
import com.lark.oapi.service.im.v1.model.CreateFileResp;
import com.lark.oapi.service.im.v1.model.CreateImageReq;
import com.lark.oapi.service.im.v1.model.CreateImageReqBody;
import com.lark.oapi.service.im.v1.model.CreateImageResp;
import com.lark.oapi.service.im.v1.model.CreateMessageReactionReq;
import com.lark.oapi.service.im.v1.model.CreateMessageReactionReqBody;
import com.lark.oapi.service.im.v1.model.CreateMessageReactionResp;
import com.lark.oapi.service.im.v1.model.CreateMessageReq;
import com.lark.oapi.service.im.v1.model.CreateMessageReqBody;
import com.lark.oapi.service.im.v1.model.CreateMessageResp;
import com.lark.oapi.service.im.v1.model.DeleteMessageReactionReq;
import com.lark.oapi.service.im.v1.model.DeleteMessageReq;
import com.lark.oapi.service.im.v1.model.DeleteMessageResp;
import com.lark.oapi.service.im.v1.model.Emoji;
import com.lark.oapi.service.im.v1.model.GetMessageResourceReq;
import com.lark.oapi.service.im.v1.model.GetMessageResourceResp;
import com.lark.oapi.service.im.v1.model.ListMessageReq;
import com.lark.oapi.service.im.v1.model.ListMessageResp;
import com.lark.oapi.service.im.v1.model.MentionEvent;
import com.lark.oapi.service.im.v1.model.P2MessageReadV1;
import com.lark.oapi.service.im.v1.model.P2MessageReceiveV1;
import com.lark.oapi.service.im.v1.model.ReplyMessageReq;
import com.lark.oapi.service.im.v1.model.ReplyMessageReqBody;
import com.lark.oapi.service.im.v1.model.ReplyMessageResp;
import com.lark.oapi.ws.Client;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * 飞书通道（PLAN-CHANNEL-GATEWAY §二 / PLAN-FEISHU-UPGRADE §二）：官方 SDK WebSocket 长连接收事件
 * + REST 发文本（引用回复/分段发送）。无需公网回调——桌面/家用场景的决定性优势。
 * 线程纪律：WS 回调线程只做解析与投递，绝不进聊天链路（阻塞区在 {@link ChannelInboundDispatcher} 的执行器里）。
 */
@Component
public class FeishuChannel implements Channel, FeishuCardApi {

    public static final String TYPE = "feishu";
    /** 出站单条上限（飞书文本消息 ~150KB，保守 4000 字符），超长按段拆分连发。 */
    static final int MAX_OUT_CHARS = 4000;
    /** 飞书开放平台频控错误码（频率受限）：退避后重试一次（PLAN-FEISHU-UPGRADE §二.10）。 */
    static final int RATE_LIMIT_CODE = 99991400;
    /** tenant_access_token 被吊销/失效错误码：飞书密钥轮转、偶发失效时触发；
     *  Lark SDK 内置 token 缓存**不会**自动清掉吊销的 token（picoclaw 实证），
     *  必须手动置 null apiClient 让下次 api() 重建 Client 拿新鲜 token。
     *  不清的后果：所有出站 API（发消息、卡片更新、reaction）持续失败直到自然刷新 token（~2h）。 */
    static final int TOKEN_INVALID_CODE = 99991663;
    private static final long RATE_LIMIT_BACKOFF_MS = 1500;
    /** 凭证预检端点（拿一次 tenant_access_token；比 SDK auth 服务更薄，失败原因直读 code）。 */
    private static final String TOKEN_ENDPOINT =
            "https://open.feishu.cn/open-apis/auth/v3/tenant_access_token/internal";
    /** bot/v3/info 端点（取机器人自身 open_id，群聊 @ 判定用，2026-12-10-feishu-group-mention）。 */
    private static final String BOT_INFO_ENDPOINT =
            "https://open.feishu.cn/open-apis/bot/v3/info";
    /** bot open_id 获取失败的节流窗口：同指纹失败后该窗口内不再重试（防重试风暴）。 */
    private static final long BOT_OPEN_ID_FAIL_THROTTLE_MS = 60_000L;

    /** 通道状态（PLAN-FEISHU-UPGRADE §二.6）：WS SDK 无连接回调，CONNECTED 为预检通过的乐观标记。 */
    enum State {
        DISABLED, ERROR, CONNECTED
    }

    private static final Logger log = LoggerFactory.getLogger(FeishuChannel.class);
    private static final ObjectMapper POST_JSON = new ObjectMapper();

    private final FeishuSettings settings;
    /** 审批回执服务（setter 注入：避免与 tools 包形成构造环）。 */
    private volatile top.dddpeter.himate.tools.ShellConfirmService confirmService;
    /** 活跃流式卡片注册表：chatId → streamer（卡片按钮回调据此反查要刷哪张卡）。 */
    private final java.util.concurrent.ConcurrentHashMap<String, FeishuCardStreamer> activeStreamers =
            new java.util.concurrent.ConcurrentHashMap<>();
    private volatile Client wsClient;
    private volatile State state = State.DISABLED;
    private volatile String lastError;
    /** REST 客户端按凭证指纹缓存复用：SDK 每个 Client 独立 token 缓存，逐条新建会反复走取 token 往返。 */
    private volatile com.lark.oapi.Client apiClient;
    private volatile String apiClientKey;
    /** 机器人 open_id 按凭证指纹缓存（群聊 @ 判定用，镜像 api() 模式）；失败不缓存结果，只记指纹+时间供节流。 */
    private volatile String botOpenId;
    private volatile String botOpenIdKey;
    private volatile long botOpenIdFailAt;
    private volatile String botOpenIdFailKey;
    private final CopyOnWriteArraySet<ChannelListener> listeners = new CopyOnWriteArraySet<>();

    public FeishuChannel(FeishuSettings settings) {
        this.settings = settings;
    }

    /** 审批服务 setter（Spring 注入；非 Spring 单测可手工调用）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setConfirmService(top.dddpeter.himate.tools.ShellConfirmService confirmService) {
        this.confirmService = confirmService;
    }

    /** 登记活跃流式卡片（dispatcher 开卡成功后调用；封卡 onDone 注销）。 */
    public void registerStreamer(String chatId, FeishuCardStreamer streamer) {
        if (chatId != null && streamer != null) {
            activeStreamers.put(chatId, streamer);
        }
    }

    /** 注销流式卡片（封卡后调用，幂等）。 */
    public void unregisterStreamer(String chatId, FeishuCardStreamer streamer) {
        if (chatId != null) {
            activeStreamers.remove(chatId, streamer);
        }
    }

    /**
     * 文本回执后刷新对应卡片（2026-12-25 确认退化方案）：卡片已无按钮，用户在聊天里
     * 回复「批准/拒绝」，dispatcher 回执 ConfirmService 成功后调此法把卡面提示行换成结果文本。
     */
    public void settleCardByChatId(String chatId, boolean approve) {
        if (chatId == null) {
            return;
        }
        FeishuCardStreamer streamer = activeStreamers.get(chatId);
        if (streamer != null) {
            java.util.concurrent.CompletableFuture.runAsync(() -> streamer.onConfirmSettled(approve));
        }
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void start(ChannelListener listener) {
        FeishuSettings.Config cfg = settings.current();
        if (!cfg.enabled() || cfg.appId().isBlank() || cfg.appSecret().isBlank()) {
            lastError = "未启用或凭证缺失（设置 → 渠道 配置后重试）";
            state = State.DISABLED;
            throw new IllegalStateException(lastError);
        }
        // 凭证预检：失败不启 WS（原实现 WS 异步连接、错误只埋在 SDK 日志里，用户无从知晓）
        String precheckError = precheckError(cfg.appId(), cfg.appSecret());
        if (precheckError != null) {
            lastError = precheckError;
            state = State.ERROR;
            throw new IllegalStateException(precheckError);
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
                // 卡片交互回调：确认按钮（批准/拒绝）回执，value 带 himateConfirmId + himateConfirmAction
                .onP2CardActionTrigger(new com.lark.oapi.event.cardcallback.P2CardActionTriggerHandler() {
                    @Override
                    public P2CardActionTriggerResponse handle(P2CardActionTrigger event) {
                        onCardAction(event);
                        return new P2CardActionTriggerResponse();
                    }
                })
                .build();
        Client client = new com.lark.oapi.ws.Client.Builder(cfg.appId(), cfg.appSecret())
                .eventHandler(dispatcher)
                .build();
        // SDK 内置重连（autoReconnect 默认开）；start 不阻塞（连接异步建立，失败由 SDK 重试，日志可见）
        client.start();
        this.wsClient = client;
        this.state = State.CONNECTED; // 预检通过的乐观标记；连接抖动由 SDK 自动重连，无回调可挂
        this.lastError = null;
        log.info("飞书 WS 长连接已启动: appId={} senders={} chats={}",
                mask(cfg.appId()), cfg.allowedSenderIds().size(), cfg.allowedChatIds().size());
        // 预热 bot open_id（2026-12-10 评审 P2）：拉取含两次 5s 超时网络往返，绝不在 WS 回调线程做——
        // 异步预取填缓存，回调线程 botOpenId() 读缓存即命中；失败只影响事件时按节流窗口懒加载
        java.util.concurrent.CompletableFuture.runAsync(this::botOpenId)
                .exceptionally(e -> {
                    log.debug("飞书 bot open_id 预热失败: {}",
                            e.getCause() == null ? e.getMessage() : e.getCause().getMessage());
                    return null;
                });
    }

    @Override
    public void stop() {
        listeners.clear();
        // SDK 2.5.3 的 com.lark.oapi.ws.Client 只有 start()，无 close/stop/shutdown（javap 实锤）。
        // 置 null 是该 SDK 版本下唯一选择——让 WS 线程变成孤儿线程，等 GC 回收。
        // 若未来 SDK 升级后提供 close API，替换此处。
        wsClient = null;
        state = State.DISABLED;
        lastError = null;
        log.info("飞书 WS 长连接已停止");
    }

    @Override
    public boolean running() {
        return wsClient != null;
    }

    /**
     * 卡片交互回调（确认按钮）：解析 value → 校验操作者白名单 → settle 审批 → 刷卡。
     *
     * <p>安全口径：operator.openId 必须在 allowedSenderIds 白名单内（与入站消息同口径），
     * 防群内他人批准。白名单为空时只放行 p2p（单聊即本人）。
     *
     * <p>线程纪律：WS 回调线程只做解析与 settle（纯内存 latch，不阻塞），刷卡丢异步——
     * 卡片更新是网络调用，绝不在回调线程做。
     */
    void onCardAction(P2CardActionTrigger event) {
        if (event == null || event.getEvent() == null) {
            return;
        }
        com.lark.oapi.event.cardcallback.model.P2CardActionTriggerData data = event.getEvent();
        com.lark.oapi.event.cardcallback.model.CallBackAction action = data.getAction();
        if (action == null || action.getValue() == null) {
            return;
        }
        Object confirmIdObj = action.getValue().get("himateConfirmId");
        Object actionObj = action.getValue().get("himateConfirmAction");
        if (confirmIdObj == null || actionObj == null) {
            return; // 非确认按钮（其它卡片交互），忽略
        }
        String confirmId = String.valueOf(confirmIdObj);
        boolean approve = "approve".equals(String.valueOf(actionObj));
        String operatorOpenId = data.getOperator() == null ? null : data.getOperator().getOpenId();
        // 白名单校验：与入站消息同口径（小写比较）。空白名单 = 未配置 → 一律拒绝：
        // 卡片回调拿不到 chat_type，无法区分单聊/群聊，放行等于让群内任何人都能批准危险操作。
        // 用户须在「设置 → 渠道」配置 allowedSenderIds 后才能在飞书侧审批。
        FeishuSettings.Config cfg = settings.current();
        java.util.Set<String> allowed = new java.util.HashSet<>();
        for (String s : cfg.allowedSenderIds()) {
            if (s != null && !s.isBlank()) {
                allowed.add(s.trim().toLowerCase());
            }
        }
        if (operatorOpenId == null || !allowed.contains(operatorOpenId.toLowerCase())) {
            log.warn("飞书卡片确认被拒：操作者不在白名单 openId={} confirmId={}",
                    mask(operatorOpenId), confirmId);
            return;
        }
        top.dddpeter.himate.tools.ShellConfirmService cs = confirmService;
        if (cs == null) {
            log.warn("飞书卡片确认失败：审批服务未注入 confirmId={}", confirmId);
            return;
        }
        boolean settled = cs.settle(confirmId, approve);
        if (!settled) {
            log.info("飞书卡片确认回执无效（已超时/已处理）: confirmId={}", confirmId);
            return;
        }
        log.info("飞书卡片确认回执: confirmId={} approve={} operator={}",
                confirmId, approve, mask(operatorOpenId));
        // 刷卡：按钮行换成结果文本（按 chatId 反查活跃 streamer）
        String chatId = data.getContext() == null ? null : data.getContext().getOpenChatId();
        FeishuCardStreamer streamer = chatId == null ? null : activeStreamers.get(chatId);
        if (streamer != null) {
            java.util.concurrent.CompletableFuture.runAsync(() -> streamer.onConfirmSettled(approve));
        }
    }

    @Override
    public java.util.Map<String, Object> status() {
        if (lastError != null) {
            return java.util.Map.of("state", state.name().toLowerCase(), "lastError", lastError);
        }
        return java.util.Map.of("state", state.name().toLowerCase());
    }

    /** 凭证预检专用 HTTP 客户端（无状态，进程级复用）。 */
    private static final java.net.http.HttpClient PRECHECK_HTTP = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(5))
            .build();

    /**
     * 凭证预检（PLAN-FEISHU-UPGRADE §二.6）：拿一次 tenant_access_token。
     *
     * @return null=通过；否则返回面向人的错误文案（凭证错/网络不通）
     */
    static String precheckError(String appId, String appSecret) {
        try {
            JsonNode node = POST_JSON.readTree(postTenantTokenRaw(appId, appSecret));
            if (node.path("code").asInt(-1) == 0 && !node.path("tenant_access_token").asText("").isBlank()) {
                return null;
            }
            int code = node.path("code").asInt(-1);
            log.warn("飞书凭证预检失败: code={} msg={}", code, node.path("msg").asText(""));
            if (code == 10003 || code == 10014 || code == 10015) {
                return "飞书拒绝了凭证：appId/appSecret 不对，或应用已停用（设置 → 渠道 重新填写）";
            }
            return "飞书凭证预检失败（code=" + code + "）：请检查凭证与应用权限后重试";
        } catch (Exception e) {
            log.warn("飞书凭证预检异常: {}", e.getMessage());
            return "连不上飞书开放平台（网络/代理问题）：" + e.getMessage();
        }
    }

    /** POST tenant_access_token 端点返回原始响应体（precheckError 与 botOpenId 共用的薄封装）。 */
    private static String postTenantTokenRaw(String appId, String appSecret) throws Exception {
        String body = "{\"app_id\":\"" + jsonEscape(appId) + "\",\"app_secret\":\"" + jsonEscape(appSecret) + "\"}";
        java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(TOKEN_ENDPOINT))
                .header("Content-Type", "application/json")
                .timeout(java.time.Duration.ofSeconds(5))
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body))
                .build();
        java.net.http.HttpResponse<String> resp =
                PRECHECK_HTTP.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
        return resp.body();
    }

    /**
     * 机器人 open_id（群聊 @ 判定用，2026-12-10-feishu-group-mention Task 3）：取自 bot/v3/info，
     * 按凭证指纹缓存（镜像 {@link #api()} 模式）。fail-closed：取不到返回 null 且不缓存结果，
     * 同指纹失败 {@link #BOT_OPEN_ID_FAIL_THROTTLE_MS} 窗口内节流。冷启动首条群聊消息有一次网络往返，
     * 命中缓存后零开销。启动时 CompletableFuture.runAsync 异步预热（2026-12-10 评审 P2：
 * 拉取含两次 5s 超时往返，禁止 WS 回调线程承担）；预热失败时首条群聊事件按节流窗口懒加载。
     */
    private String botOpenId() {
        FeishuSettings.Config cfg = settings.current();
        if (cfg.appId().isBlank() || cfg.appSecret().isBlank()) {
            return null;
        }
        String key = cfg.appId() + ":" + cfg.appSecret();
        String cached = botOpenId;
        if (cached != null && key.equals(botOpenIdKey)) {
            return cached;
        }
        if (botOpenIdFailAt != 0 && key.equals(botOpenIdFailKey)
                && System.currentTimeMillis() - botOpenIdFailAt < BOT_OPEN_ID_FAIL_THROTTLE_MS) {
            return null;
        }
        try {
            JsonNode tokenNode = POST_JSON.readTree(postTenantTokenRaw(cfg.appId(), cfg.appSecret()));
            if (tokenNode.path("code").asInt(-1) != 0) {
                log.warn("飞书 bot open_id 获取失败（tenant_access_token）: code={} msg={}",
                        tokenNode.path("code").asInt(-1), tokenNode.path("msg").asText(""));
                botOpenIdFailKey = key;
                botOpenIdFailAt = System.currentTimeMillis();
                return null;
            }
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(BOT_INFO_ENDPOINT))
                    .header("Authorization", "Bearer " + tokenNode.path("tenant_access_token").asText(""))
                    .timeout(java.time.Duration.ofSeconds(5))
                    .GET()
                    .build();
            java.net.http.HttpResponse<String> resp =
                    PRECHECK_HTTP.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            String openId = extractBotOpenId(resp.body());
            if (openId == null) {
                log.warn("飞书 bot open_id 获取失败（bot/v3/info 无 open_id）：群聊 @ 将不响应（fail-closed）");
                botOpenIdFailKey = key;
                botOpenIdFailAt = System.currentTimeMillis();
                return null;
            }
            botOpenId = openId;
            botOpenIdKey = key;
            return openId;
        } catch (Exception e) {
            log.warn("飞书 bot open_id 获取异常: {}", e.getMessage());
            botOpenIdFailKey = key;
            botOpenIdFailAt = System.currentTimeMillis();
            return null;
        }
    }

    @Override
    public void sendText(ChannelTarget target, String text) {
        sendChunks(target.chatId(), null, text == null ? "" : text);
    }

    @Override
    public void sendReply(ChannelTarget target, String replyToMessageId, String text) {
        sendChunks(target.chatId(), replyToMessageId, text == null ? "" : text);
    }

    /**
     * 分段发送：超过 {@link #MAX_OUT_CHARS} 按「换行→空格→硬切」拆片（对齐 Pi chunkText，避免拦腰截断句子），
     * 多片段尾带序号注记；首片引用 {@code replyQuote} 指定的消息，引用失败降级普通发送保送达。
     */
    private void sendChunks(String chatId, String replyQuote, String text) {
        FeishuSettings.Config cfg = settings.current();
        if (cfg.appId().isBlank() || cfg.appSecret().isBlank()) {
            log.warn("飞书发送跳过（凭证缺失）: chat={}", chatId);
            return;
        }
        List<String> chunks = chunkText(text, MAX_OUT_CHARS);
        int total = chunks.size();
        for (int i = 0; i < total; i++) {
            String body = total > 1 ? chunks.get(i) + "\n（" + (i + 1) + "/" + total + "）" : chunks.get(i);
            String replyTo = i == 0 ? replyQuote : null;
            if (!postText(chatId, replyTo, body) && replyTo != null) {
                postText(chatId, null, body);
            }
        }
    }

    /**
     * 发一条文本（{@code replyToMessageId} 非空走引用回复接口）；频控退避重试一次。
     * 返回是否成功；失败只留日志不抛出（出站不炸调用方）。
     */
    private boolean postText(String chatId, String replyToMessageId, String body) {
        return postMessage(chatId, replyToMessageId, "text", "{\"text\":\"" + jsonEscape(body) + "\"}");
    }

    /** 图片消息 content JSON（image_key 注入，转义复用文本口径）。 */
    static String imageContent(String imageKey) {
        return "{\"image_key\":\"" + jsonEscape(imageKey) + "\"}";
    }

    /** 文件消息 content JSON。 */
    static String fileContent(String fileKey) {
        return "{\"file_key\":\"" + jsonEscape(fileKey) + "\"}";
    }

    /**
     * 发一条指定类型消息（create/reply + 频控退避重试一次）；失败只留日志不抛出。
     * 通用化自 postText：image/file 等媒体消息走同一发送与重试纪律（2026-12-12）。
     */
    private boolean postMessage(String chatId, String replyToMessageId, String msgType, String content) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                com.lark.oapi.Client api = api();
                BaseResponse<?> resp;
                if (replyToMessageId == null) {
                    resp = api.im().v1().message().create(CreateMessageReq.newBuilder()
                            .receiveIdType("chat_id")
                            .createMessageReqBody(CreateMessageReqBody.newBuilder()
                                    .receiveId(chatId).msgType(msgType).content(content).build())
                            .build());
                } else {
                    resp = api.im().v1().message().reply(ReplyMessageReq.newBuilder()
                            .messageId(replyToMessageId)
                            .replyMessageReqBody(ReplyMessageReqBody.newBuilder()
                                    .msgType(msgType).content(content).build())
                            .build());
                }
                if (resp.success()) {
                    return true;
                }
                if (resp.getCode() == TOKEN_INVALID_CODE) {
                    invalidateTokenCache();
                }
                if (resp.getCode() == RATE_LIMIT_CODE && attempt == 1) {
                    Thread.sleep(RATE_LIMIT_BACKOFF_MS);
                    continue;
                }
                log.warn("飞书发送失败: chat={} type={} reply={} code={} msg={}",
                        chatId, msgType, replyToMessageId != null, resp.getCode(), resp.getMsg());
                return false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Exception e) {
                log.warn("飞书发送异常: chat={} type={} {}", chatId, msgType, e.getMessage());
                return false;
            }
        }
        return false;
    }

    // ==================== 媒体直传（2026-12-12）：回复里的 /files/ 链接飞书侧不可达，改为原生通道送达 ====================

    /**
     * 上传图片拿 image_key（{@code POST /im/v1/images}，image_type=message）。
     * SDK 收 java.io.File，须真实落盘文件。频控退避重试一次；失败返回 null（调用方保留原链接降级）。
     */
    String uploadImage(java.nio.file.Path file) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                CreateImageResp resp = api().im().v1().image().create(CreateImageReq.newBuilder()
                        .createImageReqBody(CreateImageReqBody.newBuilder()
                                .imageType("message")
                                .image(file.toFile())
                                .build())
                        .build());
                if (resp.success() && resp.getData() != null
                        && resp.getData().getImageKey() != null && !resp.getData().getImageKey().isBlank()) {
                    return resp.getData().getImageKey();
                }
                if (resp.getCode() == TOKEN_INVALID_CODE) {
                    invalidateTokenCache();
                }
                if (resp.getCode() == RATE_LIMIT_CODE && attempt == 1) {
                    Thread.sleep(RATE_LIMIT_BACKOFF_MS);
                    continue;
                }
                log.warn("飞书图片上传失败: file={} code={} msg={}", file, resp.getCode(), resp.getMsg());
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception e) {
                log.warn("飞书图片上传异常: file={} {}", file, e.getMessage());
                return null;
            }
        }
        return null;
    }

    /**
     * 上传文件拿 file_key（{@code POST /im/v1/files}）。
     * 官方 file_type 枚举：opus/mp4/pdf/doc/xls/ppt（映射见 FeishuMediaForwarder.fileTypeOf）。
     * 频控退避重试一次；失败返回 null。
     */
    String uploadFile(java.nio.file.Path file, String fileName, String fileType) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                CreateFileResp resp = api().im().v1().file().create(CreateFileReq.newBuilder()
                        .createFileReqBody(CreateFileReqBody.newBuilder()
                                .fileType(fileType)
                                .fileName(fileName)
                                .file(file.toFile())
                                .build())
                        .build());
                if (resp.success() && resp.getData() != null
                        && resp.getData().getFileKey() != null && !resp.getData().getFileKey().isBlank()) {
                    return resp.getData().getFileKey();
                }
                if (resp.getCode() == TOKEN_INVALID_CODE) {
                    invalidateTokenCache();
                }
                if (resp.getCode() == RATE_LIMIT_CODE && attempt == 1) {
                    Thread.sleep(RATE_LIMIT_BACKOFF_MS);
                    continue;
                }
                log.warn("飞书文件上传失败: file={} type={} code={} msg={}", file, fileType, resp.getCode(), resp.getMsg());
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception e) {
                log.warn("飞书文件上传异常: file={} {}", file, e.getMessage());
                return null;
            }
        }
        return null;
    }

    /** 发图片消息（引用失败降级普通发送）。 */
    boolean sendImageMessage(String chatId, String replyToMessageId, String imageKey) {
        return postMessage(chatId, replyToMessageId, "image", imageContent(imageKey));
    }

    /** 发文件消息（引用失败降级普通发送）。 */
    boolean sendFileMessage(String chatId, String replyToMessageId, String fileKey) {
        return postMessage(chatId, replyToMessageId, "file", fileContent(fileKey));
    }

    /** REST 客户端（凭证指纹缓存；并发重建无害——两个实例都合法，后写者胜）。 */
    private com.lark.oapi.Client api() {
        FeishuSettings.Config cfg = settings.current();
        String key = cfg.appId() + ":" + cfg.appSecret();
        com.lark.oapi.Client cached = apiClient;
        if (cached != null && key.equals(apiClientKey)) {
            return cached;
        }
        com.lark.oapi.Client fresh = com.lark.oapi.Client.newBuilder(cfg.appId(), cfg.appSecret()).build();
        apiClient = fresh;
        apiClientKey = key;
        return fresh;
    }

    /**
     * token 失效时手动清掉 apiClient——让下次 api() 重建 Client 拿新鲜 token。
     *  Java SDK 2.5.3 的 Client 内置 token 缓存不知道吊销事件，必须手动。
     *  并发安全：置 null 后下个 api() 调用会重建（两个实例都合法，后写者胜，与 api() 自身并发模型一致）。
     */
    private void invalidateTokenCache() {
        log.warn("飞书 token 已失效（99991663），重建 Client");
        apiClient = null;
        apiClientKey = null;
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
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                CreateMessageReactionReq req = CreateMessageReactionReq.newBuilder()
                        .messageId(messageId)
                        .createMessageReactionReqBody(CreateMessageReactionReqBody.newBuilder()
                                .reactionType(Emoji.newBuilder().emojiType("Typing").build())
                                .build())
                        .build();
                CreateMessageReactionResp resp = api().im().v1().messageReaction().create(req);
                if (resp.success() && resp.getData() != null) {
                    return resp.getData().getReactionId();
                }
                if (resp.getCode() == TOKEN_INVALID_CODE) {
                    invalidateTokenCache();
                }
                if (resp.getCode() == RATE_LIMIT_CODE && attempt == 1) {
                    Thread.sleep(RATE_LIMIT_BACKOFF_MS);
                    continue;
                }
                log.debug("Typing 回应失败: code={} msg={}", resp.getCode(), resp.getMsg());
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Exception e) {
                log.debug("Typing 回应异常: {}", e.getMessage());
                return null;
            }
        }
        return null;
    }

    /** 移除 Typing 回应（回复发出/失败后调用）；reactionId 无效时静默。 */
    void removeTypingReaction(String messageId, String reactionId) {
        if (reactionId == null || reactionId.isBlank()) {
            return;
        }
        try {
            api().im().v1().messageReaction().delete(DeleteMessageReactionReq.newBuilder()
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
            String msgType = msg.getMessageType();
            boolean p2p = "p2p".equals(chatType);
            // 群聊 @判定（2026-12-10-feishu-group-mention）：mentions 命中机器人 open_id 才算 @；
            // fail-closed——mentions 空或 open_id 取不到一律 false（未 @ 的群聊消息不触发 openId 网络调用），
            // 群聊事件最终由派发器开关+白名单门控；p2p 视为永远被 @（口径不变）
            MentionEvent[] mentions = p2p ? null : msg.getMentions();
            boolean mentionMe = p2p
                    || (mentions != null && mentions.length > 0 && isBotMentioned(mentions, botOpenId()));
            // 附件类消息无文本语义（评审 P1-3）：置空走派发器的默认提问/提示，别把 content 原始 JSON 当提问
            String text = isAttachmentType(msgType) ? "" : extractText(msg.getContent());
            if (!p2p) {
                text = stripMentionPlaceholders(text); // 群聊剥 @_user_N 占位符，p2p 不适用
            }
            long ts = toEpochMs(msg.getCreateTime(), System.currentTimeMillis());
            InboundMessage inbound = new InboundMessage(TYPE, chatId, chatType, sender, text, mentionMe, ts,
                    msg.getMessageId(), msgType, extractAttachments(msgType, msg.getContent(), 0));
            for (ChannelListener l : listeners) {
                l.onMessage(inbound);
            }
        } catch (Exception e) {
            log.warn("飞书事件解析失败: {}", e.getMessage());
        }
    }

    /** 附件类消息（无文本语义，PLAN-FEISHU-UPGRADE §二.7）：image/file/media/audio。 */
    static boolean isAttachmentType(String msgType) {
        return "image".equals(msgType) || "file".equals(msgType)
                || "media".equals(msgType) || "audio".equals(msgType);
    }

    /**
     * 群聊 @机器人 判定（2026-12-10-feishu-group-mention Task 2）：mentions 任一元素 open_id 命中即 true。
     * fail-closed：mentions 空、botOpenId 空、元素或 id 缺失一律 false——拿不准就不触发。
     */
    static boolean isBotMentioned(MentionEvent[] mentions, String botOpenId) {
        if (mentions == null || mentions.length == 0 || botOpenId == null || botOpenId.isBlank()) {
            return false;
        }
        for (MentionEvent mention : mentions) {
            if (mention != null && mention.getId() != null && botOpenId.equals(mention.getId().getOpenId())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 剥离群聊文本中的 @占位符（飞书把 mention 渲染成 {@code @_user_N}）后 trim。
     * {@code \d+} 全量匹配数字，{@code @_user_10} 不会被 {@code @_user_1} 误剥；p2p 消息无占位符不适用。
     */
    static String stripMentionPlaceholders(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("@_user_\\d+", "").trim();
    }

    /**
     * bot/v3/info 响应解析：{@code {"code":0,"bot":{"open_id":...}}} 取 open_id。
     * code≠0 / 结构异常 / open_id 空 → null（fail-closed，告警由调用方负责）。
     */
    static String extractBotOpenId(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode node = POST_JSON.readTree(body);
            if (node.path("code").asInt(-1) != 0) {
                return null;
            }
            String openId = node.path("bot").path("open_id").asText("");
            return openId.isBlank() ? null : openId;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 入站附件解析（DESIGN-FEISHU-ATTACHMENTS §3.1）：一条消息可携带多个附件。
     * image 取 {@code image_key}；file/media/audio 取 {@code file_key} + {@code file_name}；
     * post 富文本递归收集内嵌 img tag 的 {@code image_key}（内嵌图按图片分流，msgType 记 image）。
     * 任何解析异常都降级为空列表——附件解析失败不炸消息入站。
     *
     * @param baseIndex 消息内附件序号基准（post 内嵌图按出现顺序递增）
     */
    static List<ChannelAttachment> extractAttachments(String msgType, String content, int baseIndex) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = POST_JSON.readTree(content);
            return switch (msgType == null ? "" : msgType) {
                case "image" -> {
                    String key = node.path("image_key").asText("");
                    yield key.isEmpty() ? List.of()
                            : List.of(new ChannelAttachment(key, null, "image", baseIndex));
                }
                case "file", "media", "audio" -> {
                    String key = node.path("file_key").asText("");
                    if (key.isEmpty()) {
                        yield List.of();
                    }
                    String name = node.path("file_name").asText("").trim();
                    yield List.of(new ChannelAttachment(key, name.isEmpty() ? null : name, msgType, baseIndex));
                }
                case "post" -> extractPostImages(node, baseIndex);
                default -> List.of();
            };
        } catch (Exception e) {
            return List.of();
        }
    }

    /** post 富文本内嵌图片：遍历 {@code post.*.content} 各语言版本的段落数组，取 img tag 的 image_key。 */
    private static List<ChannelAttachment> extractPostImages(JsonNode root, int baseIndex) {
        JsonNode post = root.path("post");
        if (!post.isObject()) {
            return List.of();
        }
        List<ChannelAttachment> attachments = new ArrayList<>();
        post.fields().forEachRemaining(lang ->
                collectPostImages(lang.getValue().path("content"), attachments, baseIndex));
        return List.copyOf(attachments);
    }

    /** content 数组：外层每项一段落，段内每项取 img tag 的 image_key（其余 tag 忽略）。 */
    private static void collectPostImages(JsonNode paragraphs, List<ChannelAttachment> out, int baseIndex) {
        if (!paragraphs.isArray()) {
            return;
        }
        for (JsonNode paragraph : paragraphs) {
            if (!paragraph.isArray()) {
                continue;
            }
            for (JsonNode element : paragraph) {
                if (!"img".equals(element.path("tag").asText(""))) {
                    continue;
                }
                String key = element.path("image_key").asText("");
                if (key.isEmpty()) {
                    continue;
                }
                out.add(new ChannelAttachment(key, null, "image", baseIndex + out.size()));
            }
        }
    }

    /** 附件下载上限：超过则放弃落盘（对齐 Pi MAX_ATTACHMENT 口径）。 */
    static final long MAX_ATTACHMENT_BYTES = 25L * 1024 * 1024;

    /**
     * 下载消息资源（图片/文件）：{@code GET /im/v1/messages/{id}/resources/{key}}。
     * 失败原因分级（DESIGN-FEISHU-ATTACHMENTS §3.2 D8）：超限与下载失败分开返回，
     * 调用方给用户不同提示；任何失败都不抛异常（附件失败不阻断该消息的文本入站）。
     *
     * @param fileName 消息里带的原始文件名（image/post 图为 null）
     * @return 下载结果；失败时 {@code reason} 标明原因
     */
    AttachmentDownloadResult downloadResource(String messageId, String fileKey, String msgType, String fileName) {
        // fileKey 来自消息 JSON、拼进 URL 路径模板（评审 P2 加固）：字符白名单，越界直接拒绝
        if (fileKey == null || !fileKey.matches("[A-Za-z0-9_\\-]+")) {
            log.warn("飞书附件 fileKey 非法，跳过下载: msg={} key={}", messageId, fileKey);
            return AttachmentDownloadResult.failed("fileKey 非法");
        }
        try {
            GetMessageResourceReq req = GetMessageResourceReq.newBuilder()
                    .messageId(messageId)
                    .fileKey(fileKey)
                    .type("image".equals(msgType) ? "image" : "file")
                    .build();
            GetMessageResourceResp resp = api().im().v1().messageResource().get(req);
            if (!resp.success() || resp.getData() == null) {
                if (resp.getCode() == TOKEN_INVALID_CODE) {
                    invalidateTokenCache();
                }
                log.warn("飞书附件下载失败: msg={} key={} code={} msg={}",
                        messageId, fileKey, resp.getCode(), resp.getMsg());
                return AttachmentDownloadResult.failed(resp.getMsg());
            }
            byte[] bytes = resp.getData().toByteArray();
            if (bytes.length > MAX_ATTACHMENT_BYTES) {
                log.warn("飞书附件超上限不落盘: msg={} {} bytes", messageId, bytes.length);
                return AttachmentDownloadResult.tooLarge(fileName);
            }
            return AttachmentDownloadResult.ok(bytes, responseMime(resp), responseFileName(resp, fileName));
        } catch (Exception e) {
            log.warn("飞书附件下载异常: msg={} {}", messageId, e.getMessage());
            return AttachmentDownloadResult.failed(e.getMessage());
        }
    }

    /** 下载响应的 Content-Type：SDK 未给时按未知二进制处理，由下游 MIME 嗅探兜底。 */
    private static String responseMime(GetMessageResourceResp resp) {
        try {
            var raw = resp.getRawResponse();
            String ct = raw == null ? null : raw.getContentType();
            return ct == null || ct.isBlank() ? "application/octet-stream" : ct;
        } catch (Exception e) {
            return "application/octet-stream";
        }
    }

    /** 原始文件名回填：消息内容里没有 file_name（image/post 图）时用下载响应头里的文件名。 */
    private static String responseFileName(GetMessageResourceResp resp, String fileName) {
        if (fileName != null && !fileName.isBlank()) {
            return fileName;
        }
        try {
            String name = resp.getFileName();
            return name == null || name.isBlank() ? null : name;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 时间口径归一到 epoch ms：飞书不同接口的 create_time 单位不一致（事件/历史混用秒与毫秒），
     * 按量级判定（≥1e12 已是 ms；≥1e9 按秒补 000；再小按 ms 兜底）。解析失败回退 fallback。
     */
    static long toEpochMs(String createTime, long fallback) {
        try {
            long v = Long.parseLong(createTime);
            if (v >= 1_000_000_000_000L) {
                return v; // 已是 ms
            }
            if (v >= 1_000_000_000L) {
                return v * 1000; // 秒
            }
            return v;
        } catch (Exception e) {
            return fallback;
        }
    }

    /** 历史消息（补投递用）：已提取纯文本。 */
    public record HistoryMessage(String messageId, long createTimeMs, String senderId, String text,
                                 String msgType, String content) {
    }

    /**
     * 拉取会话 {@code [startMs, endMs]} 的消息（时间升序，分页拉全，上限 10 页）。
     * 失败返回空列表（补投递降级为不补，不炸启动）。无聊天历史权限时同样空列表（见 PLAN §四风险）。
     */
    public List<HistoryMessage> listMessages(String chatId, long startMs, long endMs) {
        List<HistoryMessage> result = new ArrayList<>();
        try {
            com.lark.oapi.Client api = api();
            String pageToken = null;
            for (int page = 0; page < 10; page++) {
                ListMessageReq.Builder req = ListMessageReq.newBuilder()
                        .containerIdType("chat")
                        .containerId(chatId)
                        .sortType("ByCreateTimeAsc")
                        .pageSize(50);
                if (startMs > 0) {
                    // 官方接口 start_time/end_time 是秒级（响应 create_time 才是毫秒）——评审 P0-1
                    req.startTime(String.valueOf(startMs / 1000));
                }
                if (pageToken != null && !pageToken.isBlank()) {
                    req.pageToken(pageToken);
                }
                ListMessageResp resp = api.im().v1().message().list(req.build());
                if (!resp.success() || resp.getData() == null) {
                    if (resp.getCode() == TOKEN_INVALID_CODE) {
                        invalidateTokenCache();
                    }
                    log.warn("飞书历史消息拉取失败: chat={} code={} msg={}",
                            chatId, resp.getCode(), resp.getMsg());
                    return List.of();
                }
                com.lark.oapi.service.im.v1.model.ListMessageRespBody data = resp.getData();
                if (data.getItems() != null) {
                    for (var m : data.getItems()) {
                        if (m.getDeleted() != null && m.getDeleted()) {
                            continue;
                        }
                        // 机器人自己的历史回复不是用户消息（评审 P0-3），不进补投递
                        if (m.getSender() != null && "app".equals(m.getSender().getSenderType())) {
                            continue;
                        }
                        if (m.getBody() == null || m.getBody().getContent() == null) {
                            continue;
                        }
                        String senderId = m.getSender() == null ? "" : m.getSender().getId();
                        result.add(new HistoryMessage(m.getMessageId(),
                                toEpochMs(m.getCreateTime(), 0L), senderId, extractText(m.getBody().getContent()),
                                m.getMsgType(), m.getBody().getContent()));
                    }
                }
                if (data.getHasMore() == null || !data.getHasMore() || data.getPageToken() == null) {
                    break;
                }
                pageToken = data.getPageToken();
            }
        } catch (Exception e) {
            log.warn("飞书历史消息拉取异常: chat={} {}", chatId, e.getMessage());
            return List.of();
        }
        // 排除 endMs 之后的消息（接口 end_time 不传则不设界，这里内存过滤兜底）
        return result.stream().filter(m -> m.createTimeMs() < endMs).toList();
    }

    /** 会话最新一条消息（补投递基线锚定用，ByCreateTimeDesc 取 1 条）；失败/无消息返回空列表。 */
    public List<HistoryMessage> listLatest(String chatId) {
        try {
            ListMessageResp resp = api().im().v1().message().list(ListMessageReq.newBuilder()
                    .containerIdType("chat")
                    .containerId(chatId)
                    .sortType("ByCreateTimeDesc")
                    .pageSize(1)
                    .build());
            if (!resp.success() || resp.getData() == null) {
                if (resp.getCode() == TOKEN_INVALID_CODE) {
                    invalidateTokenCache();
                }
                return List.of();
            }
            var m = resp.getData().getItems()[0];
            if (m.getBody() == null || m.getBody().getContent() == null) {
                return List.of();
            }
            String senderId = m.getSender() == null ? "" : m.getSender().getId();
            return List.of(new HistoryMessage(m.getMessageId(), toEpochMs(m.getCreateTime(), 0L),
                    senderId, extractText(m.getBody().getContent()),
                    m.getMsgType(), m.getBody().getContent()));
        } catch (Exception e) {
            log.warn("飞书最新消息拉取失败（基线不锚定）: chat={} {}", chatId, e.getMessage());
            return List.of();
        }
    }

    /**
     * content JSON 里取纯文本：post 富文本（递归收集 text tag）优先，
     * 其次 {@code {"text":"..."}} 纯文本结构，解析失败回退原文。
     * 附件类消息（image/file/media/audio，content 顶层含 image_key/file_key）返回空串——
     * 正文与附件分轨：附件由 extractAttachments 提取下载，原始 JSON 不是正文，
     * 回退原文会把资源描述当文本喂给模型（2026-12-13 补投递 pptx 事故实证）。
     */
    static String extractText(String content) {
        if (content == null) {
            return "";
        }
        if (isAttachmentContent(content)) {
            return "";
        }
        if (content.contains("\"post\"")) {
            String post = extractPostText(content);
            if (post != null) {
                return post;
            }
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

    /**
     * 附件类消息判定：content 顶层为 {@code {"image_key":..}} / {@code {"file_key":..}} 结构。
     * post 富文本内嵌图（带 text tag 之外的 image tag）不走此判定，仍由 post 分支收集文本。
     */
    static boolean isAttachmentContent(String content) {
        return content.contains("\"image_key\"") || content.contains("\"file_key\"");
    }

    /**
     * post 富文本（{@code {"title":..,"post":{"zh-cn":{"content":[[...]]}}}}）取纯文本：
     * 段落间换行、段内元素直接拼接，title 非空前置。结构不符/解析失败返回 null（调用方回退）。
     */
    private static String extractPostText(String content) {
        try {
            JsonNode root = POST_JSON.readTree(content);
            JsonNode post = root.path("post");
            if (!post.isObject()) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            post.fields().forEachRemaining(lang -> collectParagraphs(lang.getValue().path("content"), sb));
            String text = sb.toString().trim();
            if (text.isEmpty()) {
                return null;
            }
            String title = root.path("title").asText("").trim();
            return title.isEmpty() ? text : title + "\n" + text;
        } catch (Exception e) {
            return null;
        }
    }

    /** content 数组：外层每项一段落，段内每项取 text tag 直接拼（at/图片等无 text 的元素跳过）。 */
    private static void collectParagraphs(JsonNode paragraphs, StringBuilder sb) {
        if (!paragraphs.isArray()) {
            return;
        }
        for (JsonNode paragraph : paragraphs) {
            if (!paragraph.isArray()) {
                continue;
            }
            StringBuilder line = new StringBuilder();
            for (JsonNode element : paragraph) {
                String t = element.path("text").asText("");
                if (!t.isEmpty()) {
                    line.append(t);
                }
            }
            if (line.length() > 0) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(line);
            }
        }
    }

    /** 按段拆分：优先换行断点，次选空格，兜底硬切（对齐 Pi Discord chunkText）。每片 ≤ limit。 */
    static List<String> chunkText(String text, int limit) {
        List<String> chunks = new ArrayList<>();
        String rest = text == null ? "" : text.trim();
        while (rest.length() > limit) {
            int cut = rest.lastIndexOf('\n', limit);
            if (cut < limit / 2) {
                cut = rest.lastIndexOf(' ', limit);
            }
            if (cut < limit / 2) {
                cut = limit;
            }
            chunks.add(rest.substring(0, cut).stripTrailing());
            rest = rest.substring(cut).stripLeading();
        }
        if (!rest.isEmpty()) {
            chunks.add(rest);
        }
        return chunks;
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
        return appId == null ? "null" : appId.length() <= 6 ? "***" : appId.substring(0, 6) + "***";
    }

    // ==================== CardKit 卡片传输（FeishuCardApi 实现，PLAN-FEISHU-STREAMING-CARD §3.6） ====================
    // 约定：不抛异常（一律转 ApiResult）；99991400 退避 1.5s 重试一次；200850/300309 等语义码原样透传。

    @Override
    public FeishuCardApi.ApiResult createCard(String cardJson) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                CreateCardResp resp = api().cardkit().v1().card().create(CreateCardReq.newBuilder()
                        .createCardReqBody(CreateCardReqBody.newBuilder().type("card_json").data(cardJson).build())
                        .build());
                if (resp.success() && resp.getData() != null && resp.getData().getCardId() != null) {
                    return FeishuCardApi.ApiResult.ok(resp.getData().getCardId());
                }
                if (resp.getCode() == TOKEN_INVALID_CODE) {
                    invalidateTokenCache();
                }
                if (resp.getCode() == RATE_LIMIT_CODE && attempt == 1) {
                    Thread.sleep(RATE_LIMIT_BACKOFF_MS);
                    continue;
                }
                return FeishuCardApi.ApiResult.fail(resp.getCode(), resp.getMsg());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return FeishuCardApi.ApiResult.fail(-1, "interrupted");
            } catch (Exception e) {
                return FeishuCardApi.ApiResult.fail(-1, e.getMessage());
            }
        }
        return FeishuCardApi.ApiResult.fail(RATE_LIMIT_CODE, "rate limited");
    }

    @Override
    public FeishuCardApi.ApiResult sendCardMessage(String chatId, String cardId, String replyToMessageId) {
        String content = "{\"type\":\"card\",\"data\":{\"card_id\":\"" + jsonEscape(cardId) + "\"}}";
        // 引用回复失败（原消息撤回/超期）降级普通发送，保送达优先
        if (replyToMessageId != null) {
            FeishuCardApi.ApiResult replied = postInteractive(chatId, replyToMessageId, content);
            if (replied.ok()) {
                return replied;
            }
        }
        return postInteractive(chatId, null, content);
    }

    private FeishuCardApi.ApiResult postInteractive(String chatId, String replyToMessageId, String content) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                BaseResponse<?> resp;
                if (replyToMessageId == null) {
                    resp = api().im().v1().message().create(CreateMessageReq.newBuilder()
                            .receiveIdType("chat_id")
                            .createMessageReqBody(CreateMessageReqBody.newBuilder()
                                    .receiveId(chatId).msgType("interactive").content(content).build())
                            .build());
                } else {
                    resp = api().im().v1().message().reply(ReplyMessageReq.newBuilder()
                            .messageId(replyToMessageId)
                            .replyMessageReqBody(ReplyMessageReqBody.newBuilder()
                                    .msgType("interactive").content(content).build())
                            .build());
                }
                if (resp.success()) {
                    // 评审 R2：必须回传 messageId——空卡撤回（USER_STOPPED/忙态/空输出）靠它调
                    // deleteMessage，此前恒回 null 导致撤回必失败、「正在思考…」卡永久残留
                    return FeishuCardApi.ApiResult.ok(extractMessageId(resp));
                }
                if (resp.getCode() == TOKEN_INVALID_CODE) {
                    invalidateTokenCache();
                }
                if (resp.getCode() == RATE_LIMIT_CODE && attempt == 1) {
                    Thread.sleep(RATE_LIMIT_BACKOFF_MS);
                    continue;
                }
                return FeishuCardApi.ApiResult.fail(resp.getCode(), resp.getMsg());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return FeishuCardApi.ApiResult.fail(-1, "interrupted");
            } catch (Exception e) {
                return FeishuCardApi.ApiResult.fail(-1, e.getMessage());
            }
        }
        return FeishuCardApi.ApiResult.fail(RATE_LIMIT_CODE, "rate limited");
    }

    /**
     * 从 create/reply 响应提取 messageId（评审 R2）：两 Resp 均 extends
     * BaseResponse&lt;RespBody&gt;（复审核实，非自引用），RespBody 各自带 message_id（om_xxx）。
     */
    static String extractMessageId(BaseResponse<?> resp) {
        if (resp instanceof CreateMessageResp cr && cr.getData() != null) {
            return cr.getData().getMessageId();
        }
        if (resp instanceof ReplyMessageResp rr && rr.getData() != null) {
            return rr.getData().getMessageId();
        }
        return null;
    }

    @Override
    public FeishuCardApi.ApiResult elementContent(String cardId, String elementId, String content, int sequence) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                ContentCardElementResp resp = api().cardkit().v1().cardElement().content(
                        ContentCardElementReq.newBuilder()
                                .cardId(cardId)
                                .elementId(elementId)
                                .contentCardElementReqBody(ContentCardElementReqBody.newBuilder()
                                        .content(content).sequence(sequence).build())
                                .build());
                if (resp.success()) {
                    return FeishuCardApi.ApiResult.ok(null);
                }
                if (resp.getCode() == TOKEN_INVALID_CODE) {
                    invalidateTokenCache();
                }
                if (resp.getCode() == RATE_LIMIT_CODE && attempt == 1) {
                    Thread.sleep(RATE_LIMIT_BACKOFF_MS);
                    continue;
                }
                return FeishuCardApi.ApiResult.fail(resp.getCode(), resp.getMsg());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return FeishuCardApi.ApiResult.fail(-1, "interrupted");
            } catch (Exception e) {
                return FeishuCardApi.ApiResult.fail(-1, e.getMessage());
            }
        }
        return FeishuCardApi.ApiResult.fail(RATE_LIMIT_CODE, "rate limited");
    }

    @Override
    public FeishuCardApi.ApiResult updateCard(String cardId, String cardJson, int sequence) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                UpdateCardResp resp = api().cardkit().v1().card().update(UpdateCardReq.newBuilder()
                        .cardId(cardId)
                        .updateCardReqBody(UpdateCardReqBody.newBuilder()
                                .card(Card.newBuilder().type("card_json").data(cardJson).build())
                                .sequence(sequence).build())
                        .build());
                if (resp.success()) {
                    return FeishuCardApi.ApiResult.ok(null);
                }
                if (resp.getCode() == TOKEN_INVALID_CODE) {
                    invalidateTokenCache();
                }
                if (resp.getCode() == RATE_LIMIT_CODE && attempt == 1) {
                    Thread.sleep(RATE_LIMIT_BACKOFF_MS);
                    continue;
                }
                return FeishuCardApi.ApiResult.fail(resp.getCode(), resp.getMsg());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return FeishuCardApi.ApiResult.fail(-1, "interrupted");
            } catch (Exception e) {
                return FeishuCardApi.ApiResult.fail(-1, e.getMessage());
            }
        }
        return FeishuCardApi.ApiResult.fail(RATE_LIMIT_CODE, "rate limited");
    }

    @Override
    public FeishuCardApi.ApiResult cardSettings(String cardId, String settingsJson, int sequence) {
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                SettingsCardResp resp = api().cardkit().v1().card().settings(SettingsCardReq.newBuilder()
                        .cardId(cardId)
                        .settingsCardReqBody(SettingsCardReqBody.newBuilder()
                                .settings(settingsJson).sequence(sequence).build())
                        .build());
                if (resp.success()) {
                    return FeishuCardApi.ApiResult.ok(null);
                }
                if (resp.getCode() == TOKEN_INVALID_CODE) {
                    invalidateTokenCache();
                }
                if (resp.getCode() == RATE_LIMIT_CODE && attempt == 1) {
                    Thread.sleep(RATE_LIMIT_BACKOFF_MS);
                    continue;
                }
                return FeishuCardApi.ApiResult.fail(resp.getCode(), resp.getMsg());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return FeishuCardApi.ApiResult.fail(-1, "interrupted");
            } catch (Exception e) {
                return FeishuCardApi.ApiResult.fail(-1, e.getMessage());
            }
        }
        return FeishuCardApi.ApiResult.fail(RATE_LIMIT_CODE, "rate limited");
    }

    @Override
    public FeishuCardApi.ApiResult deleteMessage(String messageId) {
        try {
            DeleteMessageResp resp = api().im().v1().message().delete(
                    DeleteMessageReq.newBuilder().messageId(messageId).build());
            if (resp.getCode() == TOKEN_INVALID_CODE) {
                invalidateTokenCache();
            }
            return resp.success()
                    ? FeishuCardApi.ApiResult.ok(null)
                    : FeishuCardApi.ApiResult.fail(resp.getCode(), resp.getMsg());
        } catch (Exception e) {
            return FeishuCardApi.ApiResult.fail(-1, e.getMessage());
        }
    }

    @Override
    public FeishuCardApi.ApiResult sendTextMessage(String chatId, String replyToMessageId, String text) {
        List<String> chunks = chunkText(text, MAX_OUT_CHARS);
        int total = chunks.size();
        for (int i = 0; i < total; i++) {
            String body = total > 1 ? chunks.get(i) + "\n（" + (i + 1) + "/" + total + "）" : chunks.get(i);
            String replyTo = i == 0 ? replyToMessageId : null;
            if (!postText(chatId, replyTo, body) && replyTo != null) {
                postText(chatId, null, body);
            }
        }
        return FeishuCardApi.ApiResult.ok(null);
    }
}
