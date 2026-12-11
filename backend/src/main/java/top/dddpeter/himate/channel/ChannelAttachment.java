package top.dddpeter.himate.channel;

/**
 * 渠道入站附件描述（DESIGN-FEISHU-ATTACHMENTS §3.1）：一条消息可携带多个附件。
 *
 * @param resourceKey 飞书资源 key（image_key / file_key）
 * @param fileName    原始文件名；post 内嵌图片为 null
 * @param msgType     附件类型：image / file / media / audio（post 内嵌图记 image）
 * @param index       消息内序号（0 起），用于落盘命名去重
 */
public record ChannelAttachment(String resourceKey, String fileName, String msgType, int index) {
}
