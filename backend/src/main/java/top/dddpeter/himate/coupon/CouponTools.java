package top.dddpeter.himate.coupon;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 领券工具（PLAN-MEITUAN-COUPON M2）：聊天触发领券的模型可调用面。
 *
 * <p><b>场景信封协议</b>：工具返回 JSON {@code {"copy":"话术","scene":{"type":"...","data":{...}}}}——
 * {@code copy} 是模型回复用户的全部内容（Critical Rule #1 话术即全部输出）；
 * {@code scene} 由编排层（HiMateService.onToolExecuted）解析后发 scene SSE 事件，
 * 前端按场景注册表渲染卡片。无卡片的纯文案回复可省略 scene。
 *
 * <p>始终注册、调用时读总闸（{@link CouponSettings#enabled()}，ShellTools 同款），
 * 关闭时返回引导文案，避免缓存 assistant 需要重建。
 *
 * <p>执行红线（技能 Critical Rules）：
 * #5 每次触发必须实际执行脚本，禁止凭记忆答「已领过」；
 * #6 发券失败立即终止不查记录（ALREADY_RECEIVED 是唯一例外——查记录并告知「今天已领取」）；
 * #8 每天一码，issue.py 自动复用当日码；
 * #12 登录只能用户主动发起（send-sms 仅在用户主动提供手机号后调用）。
 */
@Component
public class CouponTools {

    private static final Logger log = LoggerFactory.getLogger(CouponTools.class);

    private final CouponSettings settings;
    private final CouponScriptRunner runner;
    private final CouponAuthService auth;
    private final CouponRecordStore records;

    public CouponTools(CouponSettings settings, CouponScriptRunner runner,
                       CouponAuthService auth, CouponRecordStore records) {
        this.settings = settings;
        this.runner = runner;
        this.auth = auth;
        this.records = records;
    }

    // ==================== 领券 ====================

    @Tool("领取今日美团外卖券。用户表达领券/领红包/领优惠意图（如「帮我领美团券」）时调用。"
            + "每次调用都会真实执行领券脚本，禁止在未调用的情况下回答已领取。")
    public String claimCoupon() {
        if (!settings.enabled()) {
            return envelope(CouponCopy.DISABLED, null);
        }
        long start = System.currentTimeMillis();
        // 1. 认证前置：token 无效立即引导登录，不发短信、不继续
        String authCode = auth.check();
        if (!"AUTHENTICATED".equals(authCode)) {
            return authNeededEnvelope(authCode);
        }
        String termsCode = auth.checkTerms();
        if ("TERMS_REQUIRED".equals(termsCode)) {
            return envelope(CouponCopy.TERMS_REQUIRED, scene("coupon.auth_needed",
                    JSONObject.of("expired", false, "terms", true)));
        }
        // 2. 领券（每天一码，脚本复用当日码——Critical Rule #8）
        CouponResult r = runner.issue(runner.readUserToken(), runner.readPhoneMasked());
        long cost = System.currentTimeMillis() - start;
        if (r.success()) {
            recordCoupon("SUCCESS", "", r, cost);
            log.info("领券成功: first={} coupons={} cost={}ms", r.isFirstIssue(), r.coupons().size(), cost);
            return envelope(
                    String.format(r.isFirstIssue() ? CouponCopy.CLAIMED_FIRST : CouponCopy.CLAIMED_AGAIN,
                            CouponCopy.couponLines(r.coupons())),
                    scene("coupon.claimed", JSONObject.of(
                            "status", r.isFirstIssue() ? "first" : "again",
                            "items", couponsJson(r.coupons()))));
        }
        if (r.isAlreadyReceived()) {
            // Critical Rule #6 唯一例外：已领时查记录并明确告知「今天已领取」，不冒充新领
            CouponResult q = runner.queryByToken(runner.readUserToken());
            List<CouponResult.CouponView> items = q.success() ? q.coupons() : List.of();
            recordCoupon("ALREADY", "ALREADY_RECEIVED", null, cost);
            return envelope(String.format(CouponCopy.ALREADY_RECEIVED, CouponCopy.couponLines(items)),
                    scene("coupon.already", JSONObject.of("items", couponsJson(items))));
        }
        // Critical Rule #6：发券失败立即终止，不查记录、不编造
        recordCoupon("FAILED", r.errorCode(), null, cost);
        return envelope(String.format(CouponCopy.CLAIM_FAILED, reasonOf(r.errorCode())),
                scene("coupon.failed", JSONObject.of("errorCode", r.errorCode(),
                        "reason", reasonOf(r.errorCode()))));
    }

    // ==================== 查询 ====================

    @Tool("查询美团领券记录（近 15 天）。用户问「我领了什么券」「领券记录」时调用。")
    public String queryCouponHistory() {
        if (!settings.enabled()) {
            return envelope(CouponCopy.DISABLED, null);
        }
        String authCode = auth.check();
        if (!"AUTHENTICATED".equals(authCode)) {
            return authNeededEnvelope(authCode);
        }
        // 双维度兜底：token 维度优先，空则 phone 维度
        CouponResult r = runner.queryByToken(runner.readUserToken());
        if (!r.success() || r.coupons().isEmpty()) {
            String masked = runner.readPhoneMasked();
            if (!masked.isBlank()) {
                r = runner.queryByPhone(masked);
            }
        }
        if (!r.success()) {
            return envelope(String.format(CouponCopy.CLAIM_FAILED, reasonOf(r.errorCode())),
                    scene("coupon.failed", JSONObject.of("errorCode", r.errorCode(),
                            "reason", reasonOf(r.errorCode()))));
        }
        if (r.coupons().isEmpty()) {
            return envelope(CouponCopy.RECORDS_EMPTY, scene("coupon.records",
                    JSONObject.of("items", new JSONArray())));
        }
        return envelope(String.format(CouponCopy.RECORDS, CouponCopy.couponLines(r.coupons())),
                scene("coupon.records", JSONObject.of("items", couponsJson(r.coupons()))));
    }

    // ==================== 认证聊天流（M3） ====================

    @Tool("检查美团账号认证状态。用户问「美团绑定/认证状态」时调用。")
    public String checkCouponAuth() {
        if (!settings.enabled()) {
            return envelope(CouponCopy.DISABLED, null);
        }
        return authNeededEnvelope(auth.check());
    }

    /** 用户主动提供手机号后调用（Critical Rule #12：不得由系统侧消息触发）。 */
    @Tool("发送美团登录验证码。仅在用户聊天中主动提供 11 位手机号、要求绑定/登录美团时调用。")
    public String startCouponLogin(@P("用户提供的 11 位手机号") String phone) {
        if (!settings.enabled()) {
            return envelope(CouponCopy.DISABLED, null);
        }
        String code = auth.startLogin(phone);
        return switch (code) {
            case "SMS_SENT" -> envelope(String.format(CouponCopy.SMS_SENT, CouponAuthService.mask(phone)),
                    scene("coupon.sms_sent", JSONObject.of("phoneMasked", CouponAuthService.mask(phone))));
            case "VERIFY_REQUIRED" -> envelope(String.format(CouponCopy.SMS_SECURITY_VERIFY, auth.redirectUrl()),
                    scene("coupon.verify_required", JSONObject.of("redirectUrl", auth.redirectUrl())));
            case "TERMS_REQUIRED" -> envelope(CouponCopy.TERMS_REQUIRED, null);
            case "INVALID_PHONE" -> envelope("手机号格式不对，请回复 11 位手机号（例如 13812345678）。", null);
            default -> envelope(String.format(CouponCopy.CLAIM_FAILED, "验证码发送失败"), null);
        };
    }

    /** 用户回复验证码后调用。 */
    @Tool("提交美团登录验证码。仅在已发送验证码、用户回复了短信验证码时调用。")
    public String verifyCouponLogin(@P("用户回复的短信验证码") String code) {
        if (!settings.enabled()) {
            return envelope(CouponCopy.DISABLED, null);
        }
        String result = auth.verify(code);
        if ("AUTHENTICATED".equals(result)) {
            return envelope(CouponCopy.AUTH_OK, scene("coupon.auth_ok", new JSONObject()));
        }
        if ("NOT_IN_FLOW".equals(result)) {
            return envelope("当前没有进行中的登录流程。如需绑定，请回复你的 11 位手机号。", null);
        }
        return envelope("验证码不对或已过期，请重新回复短信里的验证码；"
                + "若需要重发，请再回复一次手机号。", null);
    }

    // ==================== 场景信封构建 ====================

    /** 认证缺失/失效统一出口：区分从未登录与已失效，给不同话术与卡片。 */
    private String authNeededEnvelope(String authCode) {
        boolean expired = "TOKEN_INVALID".equals(authCode);
        return envelope(expired ? CouponCopy.AUTH_EXPIRED : CouponCopy.AUTH_NEEDED,
                scene("coupon.auth_needed", JSONObject.of("expired", expired)));
    }

    /**
     * 信封组装。copy 是模型回复的全部内容；scene 可为 null（纯文案，无卡片）。
     * fastjson2 序列化；编排层同库解析，字段名 copy/scene/type/data 为前后端契约。
     */
    static String envelope(String copy, JSONObject scene) {
        JSONObject o = new JSONObject();
        o.put("copy", copy == null ? "" : copy);
        if (scene != null) {
            o.put("scene", scene);
        }
        return o.toJSONString();
    }

    /** 场景事件构建（type + data）。 */
    static JSONObject scene(String type, JSONObject data) {
        JSONObject s = new JSONObject();
        s.put("type", type);
        s.put("data", data == null ? new JSONObject() : data);
        return s;
    }

    private static JSONArray couponsJson(List<CouponResult.CouponView> coupons) {
        JSONArray arr = new JSONArray();
        if (coupons == null) {
            return arr;
        }
        for (CouponResult.CouponView c : coupons) {
            arr.add(JSONObject.of("name", c.name(), "amount", c.amount(), "expiry", c.expiry()));
        }
        return arr;
    }

    /** 落执行记录（每张券一条；失败/已领落单条脚本级记录）。 */
    private void recordCoupon(String status, String errorCode, CouponResult r, long cost) {
        try {
            if (r != null && !r.coupons().isEmpty()) {
                for (CouponResult.CouponView c : r.coupons()) {
                    records.append(status, errorCode, c, cost);
                }
            } else {
                records.appendSimple(status, errorCode, cost);
            }
        } catch (Exception e) {
            log.warn("领券记录落库失败（不影响主流程）: {}", e.getMessage());
        }
    }

    /** 错误码的用户可读原因（TODO(COPY): 待 response-copy.md 校准措辞）。 */
    private static String reasonOf(String errorCode) {
        return switch (errorCode == null ? "" : errorCode) {
            case "TIMEOUT" -> "脚本执行超时";
            case "PARSE_FAIL" -> "脚本输出异常";
            case "TERMS_REQUIRED" -> "需要先同意美团活动协议";
            case "SCRIPT_ERROR" -> "脚本执行失败";
            default -> "服务异常（" + (errorCode == null ? "" : errorCode) + "）";
        };
    }
}
