package top.dddpeter.himate.channel;

/**
 * 渠道抽象（PLAN-CHANNEL-GATEWAY §一）：单接口 + 信封，钉钉/Telegram 后续只加子类。
 * 实现负责长连接生命周期与收发；消息过滤（白名单/@判定）由 {@link ChannelInboundDispatcher} 统一做，
 * 实现只把原始事件转成 {@link InboundMessage} 交给 listener。
 */
public interface Channel {

    /** 渠道类型标识（"feishu"）。 */
    String type();

    /** 建立长连接/订阅；同步返回表示启动动作完成（WS 连接本身异步），失败抛异常。 */
    void start(ChannelListener listener);

    /** 停止长连接，释放资源；幂等。 */
    void stop();

    /** 已启动且连接健康。 */
    boolean running();

    /**
     * 通道状态（设置页展示）：{@code state}=disabled/error/connecting/connected，
     * 失败时带面向人的 {@code lastError}。默认实现无细分状态。
     */
    default java.util.Map<String, Object> status() {
        return java.util.Map.of("state", running() ? "connected" : "disabled");
    }

    /** 发文本到目标会话；超长内容由实现分段（单条上限见各通道实现）。 */
    void sendText(ChannelTarget target, String text);

    /**
     * 发文本并引用渠道侧消息 {@code replyToMessageId}（对齐 Pi 渠道「回复挂触发消息下」的口径）。
     * 引用失败（原消息撤回/超期等）实现应降级为普通发送，不炸主链路；默认实现无引用能力直接发。
     */
    default void sendReply(ChannelTarget target, String replyToMessageId, String text) {
        sendText(target, text);
    }

    /** 通道事件监听（由 {@link ChannelInboundDispatcher} 实现）。 */
    interface ChannelListener {
        void onMessage(InboundMessage message);
    }
}
