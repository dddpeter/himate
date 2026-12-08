package top.dddpeter.himate.channel;

/**
 * CardKit 卡片传输缝（PLAN-FEISHU-STREAMING-CARD §3.6）：{@link FeishuCardStreamer} 只依赖本接口，
 * 生产实现包 FeishuChannel（官方 SDK），单测注入 fake 断言调用序列——SDK Builder 不支持
 * baseUrl 注入，HTTP 层不可 stub，这是唯一可测路径。
 *
 * <p>铁律：实现不得抛异常（一律转 {@link ApiResult}）；频控（99991400）由实现退避重试一次；
 * 200850/300309 等语义码原样透传给调用方分流。
 */
interface FeishuCardApi {

    /** 统一结果：ok=false 时 code/msg 为飞书响应码（或 -1 本地异常）；data 携带 cardId/messageId。 */
    record ApiResult(boolean ok, int code, String msg, String data) {

        static ApiResult ok(String data) {
            return new ApiResult(true, 0, "success", data);
        }

        static ApiResult fail(int code, String msg) {
            return new ApiResult(false, code, msg, null);
        }
    }

    /** 创建卡片实体（schema 2.0 JSON）→ data=cardId。 */
    ApiResult createCard(String cardJson);

    /** 发送卡片消息（interactive 引用 card_id）→ data=messageId；replyToMessageId 非空走引用回复，失败自动降级普通发送。 */
    ApiResult sendCardMessage(String chatId, String cardId, String replyToMessageId);

    /** 元素级流式写（answer_content 打字机）：content 全量 + sequence 严格递增。 */
    ApiResult elementContent(String cardId, String elementId, String content, int sequence);

    /** 整卡替换（面板刷新/封卡）：cardJson 全量 + sequence。 */
    ApiResult updateCard(String cardId, String cardJson, int sequence);

    /** 卡片设置（settings 为 JSON 字符串）：关流式/重开流式/写 summary。 */
    ApiResult cardSettings(String cardId, String settingsJson, int sequence);

    /** 撤回消息（空卡取消用）。 */
    ApiResult deleteMessage(String messageId);

    /** 纯文本兜底发送（分段/引用由实现内部处理）。 */
    ApiResult sendTextMessage(String chatId, String replyToMessageId, String text);
}
