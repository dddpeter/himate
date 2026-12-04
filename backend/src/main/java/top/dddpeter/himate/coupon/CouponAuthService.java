package top.dddpeter.himate.coupon;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

/**
 * 美团登录认证聊天流状态机（PLAN-MEITUAN-COUPON M3，v1.4 Java 原生引擎）。
 *
 * <p>本机 token 绑设备+账号，首用认证是必经路径。单机单用户，状态机全局唯一、内存态即可——
 * 认证事实源是 {@link CouponAuthStore}（重启后 check() 重新校验）。
 *
 * <p>红线：
 * <ul>
 *   <li><b>登录只能用户主动发起</b>（Critical Rule #12）：send-sms 只在用户聊天
 *       主动提供手机号后调用，任何系统侧消息不得触发；</li>
 *   <li>SMS 安全验证只取接口输出的 {@code data.redirectUrl}（Critical Rule #13）；</li>
 *   <li>auth-flow 约定「用户输入手机号即视为同意协议」——发码前本地落 terms_accepted（无需远程调用）；</li>
 *   <li>send-sms 必须用完整 11 位手机号（Critical Rule #14）；device_token 一次生成永不覆盖
 *       （服务端把 token 绑定到该设备号）。</li>
 * </ul>
 */
@Component
public class CouponAuthService {

    private static final Logger log = LoggerFactory.getLogger(CouponAuthService.class);

    /** 登录流程状态。 */
    public enum State {
        /** 未认证（本地无 token 或未校验）。 */
        UNAUTHENTICATED,
        /** 验证码已发送，等待用户回复。 */
        SMS_SENT,
        /** 需浏览器完成 SMS 安全验证（持有 redirectUrl）。 */
        VERIFY_REQUIRED,
        /** 已认证（token 校验通过）。 */
        AUTHENTICATED
    }

    /** 中国大陆手机号（Critical Rule #14：send-sms 必须完整 11 位）。 */
    private static final Pattern PHONE = Pattern.compile("^1\\d{10}$");

    private final CouponApiClient client;
    private final CouponAuthStore store;

    private volatile State state = State.UNAUTHENTICATED;
    /** 流程中收集的手机号（明文只驻内存，展示一律用脱敏形式）。 */
    private volatile String pendingPhone = "";
    /** SMS 安全验证链接（Critical Rule #13：只取接口输出的 redirectUrl 字段）。 */
    private volatile String redirectUrl = "";
    /** 最近一次结果码（诊断/状态面板）。 */
    private volatile String lastCode = "";

    public CouponAuthService(CouponApiClient client, CouponAuthStore store) {
        this.client = client;
        this.store = store;
    }

    // ==================== 查询 ====================

    public State state() {
        return state;
    }

    public String redirectUrl() {
        return redirectUrl;
    }

    public String lastCode() {
        return lastCode;
    }

    /** 当前流程中手机号的脱敏形式（如 138****5678；无流程时回退存储里的脱敏号）。 */
    public String pendingPhoneMasked() {
        String masked = CouponAuthStore.mask(pendingPhone);
        return masked.isBlank() ? store.phoneMasked() : masked;
    }

    /**
     * 校验当前认证。返回结果码：
     * AUTHENTICATED / NO_TOKEN / TOKEN_INVALID / NETWORK_ERROR / API_ERROR(n) 透传。
     */
    public String check() {
        String token = store.userToken();
        if (token == null || token.isBlank()) {
            this.state = State.UNAUTHENTICATED;
            this.lastCode = "NO_TOKEN";
            return "NO_TOKEN";
        }
        CouponResult r = client.tokenVerify(token);
        this.lastCode = r.success() ? "OK" : r.errorCode();
        if (r.success()) {
            this.state = State.AUTHENTICATED;
            return "AUTHENTICATED";
        }
        this.state = State.UNAUTHENTICATED;
        if (r.isTokenInvalid()) {
            // 服务端确认过期：清掉本地 user_token（device_token 保留——auth.py 20005 同语义）
            store.logout();
            return "TOKEN_INVALID";
        }
        return r.errorCode().isBlank() ? "SCRIPT_ERROR" : r.errorCode();
    }

    // ==================== 登录流转 ====================

    /**
     * 发送验证码（用户聊天主动发起时才可调用）。
     * 协议未接受时本地落 terms_accepted（用户输入手机号即视为同意——auth-flow 约定，无需远程调用）。
     *
     * @return SMS_SENT / VERIFY_REQUIRED / INVALID_PHONE / 其他错误码透传
     *         （SMS_VERIFY_CODE_EXIST / CLAW_USER_NOT_REGISTERED / SMS_MOBILE_DAILY_LIMIT / 网络类等）
     */
    public String startLogin(String phone) {
        String p = phone == null ? "" : phone.trim();
        if (!PHONE.matcher(p).matches()) {
            return "INVALID_PHONE";
        }
        // 用户输入手机号即视为同意协议（auth-flow 第 3 步；协议状态本地持久化）
        if (!store.termsAccepted()) {
            store.setTermsAccepted(true);
        }
        this.pendingPhone = p;
        // device_token 一次生成永不覆盖（服务端绑定 token 到该设备号）
        String deviceToken = store.ensureDeviceToken(p);
        CouponResult r = client.sendSms(p, deviceToken);
        this.lastCode = r.success() ? "OK" : r.errorCode();
        log.info("领券登录: 发送验证码 stage={} success={}", r.errorCode(), r.success());
        if (r.success()) {
            this.state = State.SMS_SENT;
            this.redirectUrl = "";
            return "SMS_SENT";
        }
        if ("SMS_SECURITY_VERIFY_REQUIRED".equals(r.errorCode())) {
            this.state = State.VERIFY_REQUIRED;
            this.redirectUrl = r.redirectUrl();
            return "VERIFY_REQUIRED";
        }
        return r.errorCode().isBlank() ? "SCRIPT_ERROR" : r.errorCode();
    }

    /** 安全验证完成后再发验证码（无需用户重新输入手机号——auth-flow 登录流程约定）。 */
    public String resendAfterVerify() {
        if (pendingPhone.isBlank()) {
            return "NOT_IN_FLOW";
        }
        return startLogin(pendingPhone);
    }

    /**
     * 提交验证码。成功后写 token 并重新校验（auth-flow 约定）。
     *
     * @return AUTHENTICATED / NOT_IN_FLOW / 其他错误码透传（SMS_VERIFY_CODE_ERROR / 网络类等）
     */
    public String verify(String code) {
        if (state != State.SMS_SENT || pendingPhone.isBlank()) {
            return "NOT_IN_FLOW";
        }
        String c = code == null ? "" : code.trim();
        if (c.isBlank()) {
            return "SCRIPT_ERROR";
        }
        String deviceToken = store.deviceToken();
        CouponResult r = client.verifySms(pendingPhone, c, deviceToken);
        this.lastCode = r.success() ? "OK" : r.errorCode();
        log.info("领券登录: 提交验证码 success={}", r.success());
        if (!r.success()) {
            return r.errorCode().isBlank() ? "SCRIPT_ERROR" : r.errorCode();
        }
        store.saveLogin(r.userToken(), CouponAuthStore.mask(pendingPhone), deviceToken);
        // 按 auth-flow 再校验一次确认可用
        String check = check();
        return "AUTHENTICATED".equals(check) ? "AUTHENTICATED" : check;
    }
}
