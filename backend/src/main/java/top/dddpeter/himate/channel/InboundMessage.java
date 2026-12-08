package top.dddpeter.himate.channel;

/**
 * 渠道消息信封（PLAN-CHANNEL-GATEWAY §一）：通道收到的入站消息与出站目标的公共抽象，
 * 通道自身不知 HiMate 会话——映射全部落在 {@link ChannelBindingRegistry}。
 *
 * @param channelType 渠道类型（"feishu"）
 * @param chatId      渠道侧会话标识（飞书 chat open_id，p2p 与群聊同形）
 * @param chatType    p2p / group
 * @param senderId    发送者标识（飞书 open_id）
 * @param text        消息文本（已剥 @ 前缀）
 * @param mentionMe   群聊 @机器人判定（p2p 恒 true）
 * @param ts          事件时间戳（epoch ms）
 * @param messageId   渠道侧消息 id（飞书 om_xxx；Typing 回应等消息级操作需要）
 */
public record InboundMessage(
        String channelType,
        String chatId,
        String chatType,
        String senderId,
        String text,
        boolean mentionMe,
        long ts,
        String messageId) {
}
