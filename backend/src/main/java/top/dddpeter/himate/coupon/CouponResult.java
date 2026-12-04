package top.dddpeter.himate.coupon;

import java.util.List;

/**
 * 技能脚本执行结果（PLAN-MEITUAN-COUPON M1，已按真实脚本契约校准）。
 *
 * <p>判定契约（来自 auth.py / issue.py / query.py 实测）：
 * <ul>
 *   <li>成功/失败以 JSON {@code success} 字段为准——issue.py 的业务错误分支（如 ALREADY_RECEIVED）
 *       退出码为 0，<b>exit code 不可靠</b>；</li>
 *   <li>错误码取 {@code error} 字段（如 ALREADY_RECEIVED/SMS_SECURITY_VERIFY_REQUIRED），
 *       token-verify 的失效原因在 {@code reason} 字段（no_token / token_expired_or_invalid）；</li>
 *   <li>token-verify valid=true 时输出携带 user_token / phone_masked（身份随结果传递，见 {@link #userToken()}）；</li>
 *   <li>send-sms 安全验证限流（20010）输出 {@code redirect_url}（Critical Rule #13 只取该字段）。</li>
 * </ul>
 *
 * @param success     JSON success 字段（脚本执行与业务双重含义）
 * @param isFirstIssue issue.py：当日是否首次发券
 * @param errorCode   error → reason → 兜底 SCRIPT_ERROR
 * @param message     脚本输出的用户可读文案（失败话术优先透传）
 * @param coupons     券明细（format_coupon 输出结构，见 {@link CouponView}）
 * @param raw         脱敏后的原始输出（日志/联调，永不含完整 token）
 * @param userToken   token-verify valid=true 时携带（身份传递；toString 已脱敏）
 * @param phoneMasked 同上（脱敏手机号，可直接展示）
 * @param redirectUrl send-sms 安全验证链接（仅 20010 时非空）
 */
public record CouponResult(boolean success, boolean isFirstIssue, String errorCode, String message,
                           List<CouponView> coupons, String raw,
                           String userToken, String phoneMasked, String redirectUrl) {

    /**
     * 单张券的可展示视图（对齐 common.py format_coupon 输出）：
     * name / discount_amount / use_condition / valid_start / valid_end / jump_url。
     */
    public record CouponView(String name, String amount, String useCondition,
                             String validStart, String validEnd, String jumpUrl) {
    }

    public CouponResult {
        errorCode = errorCode == null ? "" : errorCode;
        message = message == null ? "" : message;
        coupons = coupons == null ? List.of() : coupons;
        raw = raw == null ? "" : raw;
        userToken = userToken == null ? "" : userToken;
        phoneMasked = phoneMasked == null ? "" : phoneMasked;
        redirectUrl = redirectUrl == null ? "" : redirectUrl;
    }

    /** toString 全字段脱敏（防日志/诊断意外打印 token——Critical Rule #10）。 */
    @Override
    public String toString() {
        return "CouponResult[success=" + success + ", isFirstIssue=" + isFirstIssue
                + ", errorCode=" + errorCode + ", message=" + message
                + ", coupons=" + coupons.size()
                + ", userToken=" + (userToken.isEmpty() ? "" : "«REDACTED»")
                + ", phoneMasked=" + phoneMasked
                + ", redirectUrl=" + redirectUrl + "]";
    }

    public static CouponResult ok(boolean firstIssue, List<CouponView> coupons, String raw) {
        return new CouponResult(true, firstIssue, "", "", coupons, raw, "", "", "");
    }

    public static CouponResult fail(String errorCode, String raw) {
        return new CouponResult(false, false, errorCode, "", List.of(), raw, "", "", "");
    }

    /** token-verify 成功（携带身份）。 */
    public static CouponResult verified(String userToken, String phoneMasked, String raw) {
        return new CouponResult(true, false, "", "", List.of(), raw, userToken, phoneMasked, "");
    }

    public boolean isAlreadyReceived() {
        return "ALREADY_RECEIVED".equals(errorCode);
    }

    /** 本地无 token（从未登录或被 logout）。 */
    public boolean isNoToken() {
        return "NO_TOKEN".equals(errorCode) || "no_token".equals(errorCode);
    }

    /** 服务端确认 token 过期/失效（token_expired_or_invalid，20005）。 */
    public boolean isTokenInvalid() {
        return "TOKEN_INVALID".equals(errorCode) || "token_expired_or_invalid".equals(errorCode);
    }

    /** 网络类失败（不是认证问题，不应引导登录）。 */
    public boolean isNetworkError() {
        return "NETWORK_ERROR".equals(errorCode) || "TIMEOUT".equals(errorCode);
    }
}
