package top.dddpeter.himate.channel;

/**
 * 渠道消息信封（PLAN-CHANNEL-GATEWAY §一 / PLAN-FEISHU-UPGRADE §二.7）：通道收到的入站消息
 * 与出站目标的公共抽象，通道自身不知 HiMate 会话——映射全部落在 {@link ChannelBindingRegistry}。
 *
 * @param channelType 渠道类型（"feishu"）
 * @param chatId      渠道侧会话标识（飞书 chat open_id，p2p 与群聊同形）
 * @param chatType    p2p / group
 * @param senderId    发送者标识（飞书 open_id）
 * @param text        消息文本（已剥 @ 前缀；附件类消息为空）
 * @param mentionMe   群聊 @机器人判定（p2p 恒 true）
 * @param ts          事件时间戳（epoch ms）
 * @param messageId   渠道侧消息 id（飞书 om_xxx；Typing 回应/引用回复/资源下载需要）
 * @param msgType     飞书消息类型（text/image/file/media/audio/post…；附件下载依据，null 安全）
 * @param fileKey     附件资源 key（image_key/file_key；非附件消息为 null）
 * @param fileName    附件原始文件名（file/media 消息才有；推断扩展名用，可为 null）
 */
public record InboundMessage(
        String channelType,
        String chatId,
        String chatType,
        String senderId,
        String text,
        boolean mentionMe,
        long ts,
        String messageId,
        String msgType,
        String fileKey,
        String fileName) {
}
