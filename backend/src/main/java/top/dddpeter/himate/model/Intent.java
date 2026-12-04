package top.dddpeter.himate.model;

/**
 * 用户意图分类。对应 Service 层不同的处理分支。
 */
public enum Intent {
    SIMPLE_CHAT,          // 普通问答
    FILE_QA,              // 文件问答
    RESEARCH,             // 深度调研（调用 MCP 工具）
    MEDIA_GENERATION,     // 媒体生成（图片/音频/PPT）
    COUPON_CLAIM,         // 领券执行（走 chat 链路，CouponTools 承接；仅遥测口径区分）
    COUPON_QUERY          // 查领券记录（同上）
}
