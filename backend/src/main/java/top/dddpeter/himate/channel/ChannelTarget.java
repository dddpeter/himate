package top.dddpeter.himate.channel;

/** 出站目标：与 HiMate sessionId 的映射落在绑定表，通道自身不知会话。 */
public record ChannelTarget(String channelType, String chatId) {
}
