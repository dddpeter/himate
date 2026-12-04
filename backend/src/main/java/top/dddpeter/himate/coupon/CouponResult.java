package top.dddpeter.himate.coupon;

import java.util.List;

/**
 * 技能脚本执行结果（PLAN-MEITUAN-COUPON M1）。
 *
 * <p>统一出口：success / isFirstIssue / errorCode / coupons[]（名称/面额/有效期）/ raw。
 * {@code raw} 保留脚本原始 JSON 便于联调校准（已脱敏，不含完整 token）。
 *
 * @param success      脚本执行并解析成功
 * @param isFirstIssue 当日是否首次发券（false 可能是复用当日码再确认）
 * @param errorCode    错误码（ALREADY_RECEIVED / TOKEN_INVALID / NO_TOKEN / TERMS_REQUIRED /
 *                     SMS_SECURITY_VERIFY_REQUIRED / SCRIPT_ERROR / TIMEOUT / PARSE_FAIL 等）
 * @param coupons      券明细（解析失败为空列表）
 * @param raw          脱敏后的原始输出（日志/联调用，永远不含完整 token）
 */
public record CouponResult(boolean success, boolean isFirstIssue, String errorCode,
                           List<CouponView> coupons, String raw) {

    /** 单张券的可展示视图（名称/面额/有效期，与技能展示格式对齐）。 */
    public record CouponView(String name, String amount, String expiry) {
    }

    public static CouponResult ok(boolean firstIssue, List<CouponView> coupons, String raw) {
        return new CouponResult(true, firstIssue, "", coupons == null ? List.of() : coupons, raw);
    }

    public static CouponResult fail(String errorCode, String raw) {
        return new CouponResult(false, false, errorCode == null ? "SCRIPT_ERROR" : errorCode, List.of(), raw);
    }

    public boolean isAlreadyReceived() {
        return "ALREADY_RECEIVED".equals(errorCode);
    }

    public boolean isTokenInvalid() {
        return "TOKEN_INVALID".equals(errorCode) || "NO_TOKEN".equals(errorCode);
    }
}
