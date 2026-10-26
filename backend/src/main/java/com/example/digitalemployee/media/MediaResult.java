package com.example.digitalemployee.media;

/**
 * 媒体生成结果（值对象）。
 *
 * <p>provider 生成成功后填充 {@code remoteUrl}；若启用了本地化持久化，
 * 由 {@code MediaStorageService} 下载后填充 {@code localPath}。
 * 失败时 {@code success=false} 并填充 {@code errorMessage}，不抛异常打断主流程。
 *
 * @param success       是否成功
 * @param remoteUrl     provider 原始返回的资源 URL（可能是临时签名 URL）
 * @param localPath     本地化后的相对路径（如 {@code "abc.png"}），未本地化时为 null
 * @param mediaType     媒体类型，对齐前端契约：{@code "image"} / {@code "audio"} / {@code "ppt"}
 * @param providerName  产出该结果的 provider 名（归属标记）
 * @param errorMessage  失败原因（success=false 时填充）
 */
public record MediaResult(
        boolean success,
        String remoteUrl,
        String localPath,
        String mediaType,
        String providerName,
        String errorMessage
) {
    /** 成功结果便捷构造（未本地化）。 */
    public static MediaResult ok(String remoteUrl, String mediaType, String providerName) {
        return new MediaResult(true, remoteUrl, null, mediaType, providerName, null);
    }

    /** 失败结果便捷构造。 */
    public static MediaResult error(String providerName, String errorMessage) {
        return new MediaResult(false, null, null, null, providerName, errorMessage);
    }

    /** 拿到最终可直接访问的资源 URL：本地路径转 /files/ 前缀，否则远程 URL。 */
    public String location() {
        if (localPath != null) {
            return "/files/" + localPath;
        }
        return remoteUrl;
    }
}
