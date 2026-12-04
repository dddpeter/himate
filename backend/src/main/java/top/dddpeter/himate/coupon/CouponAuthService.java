package top.dddpeter.himate.coupon;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

/**
 * 美团登录认证聊天流状态机（PLAN-MEITUAN-COUPON M3）。
 *
 * <p>本机无 Hermes 侧 token（绑设备不可迁移），首用认证是必经路径。单机单用户，
 * 状态机全局唯一、内存态即可——真正的认证事实源是 token 文件（重启后 check() 重新校验）。
 *
 * <p>红线：
 * <ul>
 *   <li><b>登录只能用户主动发起</b>（Critical Rule #12）：send-sms 只在用户聊天
 *       主动提供手机号后调用，任何系统侧消息不得触发；</li>
 *   <li>SMS 安全验证只取脚本输出的 {@code redirect_url}（Critical Rule #13）。</li>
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
        /** 需浏览器完成 SMS 安全验证（持有 redirect_url）。 */
        VERIFY_REQUIRED,
        /** 已认证（token 校验通过）。 */
        AUTHENTICATED
    }

    /** 中国大陆手机号（登录入口校验）。 */
    private static final Pattern PHONE = Pattern.compile("^1\\d{10}$");

    private final CouponScriptRunner runner;

    private volatile State state = State.UNAUTHENTICATED;
    /** 流程中收集的手机号（明文只驻内存，展示一律用脱敏形式）。 */
    private volatile String pendingPhone = "";
    /** SMS 安全验证链接（Critical Rule #13：只取脚本输出的 redirect_url）。 */
    private volatile String redirectUrl = "";
    /** 最近一次结果码（诊断/状态面板）。 */
    private volatile String lastCode = "";

    public CouponAuthService(CouponScriptRunner runner) {
        this.runner = runner;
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

    /** 当前流程中手机号的脱敏形式（如 138****1234；无流程时为空）。 */
    public String pendingPhoneMasked() {
        return mask(pendingPhone);
    }

    // ==================== 登录流转 ====================

    /**
     * 发送验证码（用户聊天主动发起时才可调用）。返回结果码：
     * SMS_SENT / VERIFY_REQUIRED / TERMS_REQUIRED / INVALID_PHONE / SCRIPT_ERROR。
     */
    public String startLogin(String phone) {
        String p = phone == null ? "" : phone.trim();
        if (!PHONE.matcher(p).matches()) {
            return "INVALID_PHONE";
        }
        this.pendingPhone = p;
        CouponResult r = runner.sendSms(p);
        this.lastCode = r.errorCode();
        log.info("领券登录: 发送验证码 stage={} success={}", r.errorCode(), r.success());
        if (r.success()) {
            this.state = State.SMS_SENT;
            this.redirectUrl = "";
            return "SMS_SENT";
        }
        // TODO(SCRIPT): SMS_SECURITY_VERIFY_REQUIRED 时脚本输出 redirect_url，字段名待联调校准
        String url = extractRedirectUrl(r.raw());
        if ("SMS_SECURITY_VERIFY_REQUIRED".equals(r.errorCode()) && url != null && !url.isBlank()) {
            this.state = State.VERIFY_REQUIRED;
            this.redirectUrl = url;
            return "VERIFY_REQUIRED";
        }
        if ("TERMS_REQUIRED".equals(r.errorCode())) {
            this.state = State.UNAUTHENTICATED;
            return "TERMS_REQUIRED";
        }
        return "SCRIPT_ERROR";
    }

    /**
     * 提交验证码。返回结果码：AUTHENTICATED / SCRIPT_ERROR / NOT_IN_FLOW。
     */
    public String verify(String code) {
        if (state != State.SMS_SENT || pendingPhone.isBlank()) {
            return "NOT_IN_FLOW";
        }
        String c = code == null ? "" : code.trim();
        if (c.isBlank()) {
            return "SCRIPT_ERROR";
        }
        CouponResult r = runner.verifySms(pendingPhone, c);
        this.lastCode = r.errorCode();
        log.info("领券登录: 提交验证码 success={}", r.success());
        if (r.success()) {
            this.state = State.AUTHENTICATED;
            this.redirectUrl = "";
            return "AUTHENTICATED";
        }
        return "SCRIPT_ERROR";
    }

    /**
     * 校验当前认证（token-verify）。返回结果码：
     * AUTHENTICATED / NO_TOKEN / TOKEN_INVALID / TERMS_REQUIRED / SCRIPT_ERROR。
     * 认证通过会推进状态机（token 文件是事实源）。
     */
    public String check() {
        CouponResult r = runner.tokenVerify();
        this.lastCode = r.success() ? "OK" : r.errorCode();
        if (r.success()) {
            this.state = State.AUTHENTICATED;
            return "AUTHENTICATED";
        }
        this.state = State.UNAUTHENTICATED;
        return r.isTokenInvalid() ? r.errorCode() : (r.errorCode().isBlank() ? "SCRIPT_ERROR" : r.errorCode());
    }

    /** 协议（terms）检查。返回结果码：TERMS_OK / TERMS_REQUIRED / NO_TOKEN / SCRIPT_ERROR。 */
    public String checkTerms() {
        CouponResult r = runner.termsCheck();
        this.lastCode = r.success() ? "OK" : r.errorCode();
        if (r.success()) {
            return "TERMS_OK";
        }
        return "TERMS_REQUIRED".equals(r.errorCode()) ? "TERMS_REQUIRED"
                : (r.isTokenInvalid() ? r.errorCode() : "SCRIPT_ERROR");
    }

    // ==================== 内部 ====================

    /** TODO(SCRIPT): 从脚本输出提取 redirect_url（raw 已脱敏，URL 不含 token 可保留）。 */
    private static String extractRedirectUrl(String raw) {
        if (raw == null) {
            return "";
        }
        java.util.regex.Matcher m = Pattern.compile("https?://\\S+").matcher(raw);
        return m.find() ? m.group() : "";
    }

    /** 手机号脱敏：138****1234。 */
    public static String mask(String phone) {
        if (phone == null || phone.length() != 11) {
            return "";
        }
        return phone.substring(0, 3) + "****" + phone.substring(7);
    }
}
