package top.dddpeter.himate.channel;

/**
 * 附件下载结果（DESIGN-FEISHU-ATTACHMENTS §3.2 D8）：下载失败原因分级，
 * 让「超限 / 下载失败 / 类型不支持 / 落盘失败」给用户不同的可执行提示。
 *
 * @param ok       是否下载成功
 * @param data     附件字节（失败时为 null）
 * @param mimeType 响应声明的 MIME（嗅探不出时由下游 {@code AttachmentMime} 兜底）
 * @param reason   失败原因分类
 * @param fileName 关联文件名（超限/不支持/落盘失败时用于提示语）
 * @param detail   失败细节（写日志用，不直接面向用户）
 */
public record AttachmentDownloadResult(
        boolean ok, byte[] data, String mimeType, Reason reason, String fileName, String detail) {

    /** 失败原因分类。 */
    public enum Reason {
        OK, TOO_LARGE, DOWNLOAD_FAILED, UNSUPPORTED_TYPE, SAVE_FAILED
    }

    public static AttachmentDownloadResult ok(byte[] data, String mimeType) {
        return new AttachmentDownloadResult(true, data, mimeType, Reason.OK, null, null);
    }

    /** 成功且带文件名（飞书资源下载响应头里的文件名可回填原始名，image 消息尤其需要）。 */
    public static AttachmentDownloadResult ok(byte[] data, String mimeType, String fileName) {
        return new AttachmentDownloadResult(true, data, mimeType, Reason.OK, fileName, null);
    }

    public static AttachmentDownloadResult tooLarge(String fileName) {
        return new AttachmentDownloadResult(false, null, null, Reason.TOO_LARGE, fileName, null);
    }

    public static AttachmentDownloadResult failed(String detail) {
        return new AttachmentDownloadResult(false, null, null, Reason.DOWNLOAD_FAILED, null, detail);
    }

    public static AttachmentDownloadResult unsupportedType(String fileName, String mimeType) {
        return new AttachmentDownloadResult(false, null, mimeType, Reason.UNSUPPORTED_TYPE, fileName, null);
    }

    public static AttachmentDownloadResult saveFailed(String fileName, String detail) {
        return new AttachmentDownloadResult(false, null, null, Reason.SAVE_FAILED, fileName, detail);
    }
}
