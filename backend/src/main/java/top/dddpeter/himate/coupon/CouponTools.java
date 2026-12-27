package top.dddpeter.himate.coupon;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 领券工具（PLAN-MEITUAN-COUPON M2，v1.4 Java 原生执行引擎）：
 * 聊天触发领券的模型可调用面。
 *
 * <p><b>场景信封协议</b>：工具返回 JSON {@code {"copy":"话术","scene":{"type":"...","data":{...}}}}——
 * {@code copy} 是模型回复用户的全部内容（Critical Rule #1 话术即全部输出，文案来自
 * CouponCopy 的官方原文）；{@code scene} 由编排层（HiMateService.onToolExecuted）解析后发
 * scene SSE 事件，前端按场景注册表渲染卡片。无卡片的纯文案回复可省略 scene。
 *
 * <p>始终注册、调用时读总闸（{@link CouponSettings#enabled()}，ShellTools 同款），
 * 关闭时返回引导文案，避免缓存 assistant 需要重建。
 *
 * <p>执行红线（技能 Critical Rules）：
 * #5 每次触发必须实际执行（HTTP 真实调用），禁止凭记忆答「已领过」；
 * #6 发券失败立即终止不查询（ALREADY_RECEIVED 是唯一例外——查当天记录并明确告知「今天已领取」）；
 * #7 is_first_issue 首次/重复话术必须区分（当日码复用即 false——issue.py 同语义）；
 * #8 每天一码（redeemCode = MD5(token_手机脱敏_日期)，当日复用）；
 * #12 登录只能用户主动发起。
 *
 * <p>技能 SKILL.md 的「领券后询问定时自动领券」步骤在 HiMate 侧跳过——v1.1 已拍板不做定时领券。
 */
@Component
public class CouponTools {

    private static final Logger log = LoggerFactory.getLogger(CouponTools.class);

    /** 查询记录的默认天数（近 15 天，与场景中心记录面板一致）。 */
    private static final int QUERY_DAYS = 15;
    private static final DateTimeFormatter QUERY_DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final CouponSettings settings;
    private final CouponApiClient client;
    private final CouponAuthStore store;
    private final CouponAuthService auth;
    private final CouponRecordStore records;

    public CouponTools(CouponSettings settings, CouponApiClient client, CouponAuthStore store,
                       CouponAuthService auth, CouponRecordStore records) {
        this.settings = settings;
        this.client = client;
        this.store = store;
        this.auth = auth;
        this.records = records;
    }

    // ==================== 领券 ====================

    @Tool("领取今日美团外卖券。用户表达领券/领红包/领优惠意图（如「帮我领美团券」「领取美团权益」）时调用。"
            + "每次调用都会真实执行领券请求，禁止在未调用的情况下回答已领取。")
    public String claimCoupon() {
        if (!settings.enabled()) {
            return envelope(CouponCopy.DISABLED, null);
        }
        long start = System.currentTimeMillis();
        // 1. 认证前置
        String authCode = auth.check();
        if (!"AUTHENTICATED".equals(authCode)) {
            return authNeededEnvelope(authCode);
        }
        // 2. 协议前置（本地状态）
        if (!store.termsAccepted()) {
            return envelope(CouponCopy.TERMS_NOTICE,
                    scene("coupon.auth_needed", JSONObject.of("expired", false, "termsAccepted", false)));
        }
        // 3. 每天一码：当日已有码复用（is_first_issue=false），否则新生成（issue.py 同语义）
        String token = store.userToken();
        String masked = store.phoneMasked();
        String today = LocalDate.now(ZONE).format(QUERY_DATE_FMT);
        String existing = records.todayRedeemCode();
        String redeemCode = existing.isBlank()
                ? CouponAuthStore.md5(token + "_" + masked + "_" + today)
                : existing;
        boolean firstIssue = existing.isBlank();
        CouponResult r = client.issue(settings.subChannelCode(), token, redeemCode, firstIssue);
        long cost = System.currentTimeMillis() - start;
        if (r.success()) {
            recordCoupon("SUCCESS", "", r, cost, redeemCode);
            String copy = r.isFirstIssue()
                    ? String.format(CouponCopy.CLAIMED_FIRST, r.coupons().size(), CouponCopy.couponLines(r.coupons()))
                    : String.format(CouponCopy.CLAIMED_AGAIN, CouponCopy.couponLines(r.coupons()));
            log.info("领券成功: first={} coupons={} cost={}ms", r.isFirstIssue(), r.coupons().size(), cost);
            return envelope(copy, scene("coupon.claimed", JSONObject.of(
                    "status", r.isFirstIssue() ? "first" : "again",
                    "items", couponsJson(r.coupons()))));
        }
        if (r.isAlreadyReceived()) {
            // Critical Rule #6 唯一例外：查当天记录（发查一体接口），明确告知「今天已领取的券」而非新领
            CouponResult q = client.query(settings.subChannelCode(), token, List.of(redeemCode));
            List<CouponResult.CouponView> items = q.success() ? q.coupons() : List.of();
            recordCoupon("ALREADY", "ALREADY_RECEIVED", null, cost, redeemCode);
            String copy = CouponCopy.claimFailure(r);
            if (!items.isEmpty()) {
                copy = copy + "\n\n以下是今天已领取的券：\n\n" + CouponCopy.couponLines(items);
            }
            return envelope(copy, scene("coupon.already", JSONObject.of("items", couponsJson(items))));
        }
        // Critical Rule #6：发券失败立即终止，不查询、不编造
        recordCoupon("FAILED", r.errorCode(), null, cost, redeemCode);
        String reason = CouponCopy.claimFailure(r);
        return envelope(reason, scene("coupon.failed", JSONObject.of("errorCode", r.errorCode(), "reason", reason)));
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
        String dateRange = queryDateRange();
        List<String> codes = records.recentRedeemCodes(QUERY_DAYS);
        if (codes.isEmpty()) {
            return envelope(String.format(CouponCopy.RECORDS_EMPTY, dateRange),
                    scene("coupon.records", JSONObject.of("items", new JSONArray(), "dateRange", dateRange)));
        }
        CouponResult r = client.query(settings.subChannelCode(), store.userToken(), codes);
        if (!r.success()) {
            String reason = CouponCopy.claimFailure(r);
            return envelope(reason,
                    scene("coupon.failed", JSONObject.of("errorCode", r.errorCode(), "reason", reason)));
        }
        // 场景 D：按「领券码 → 领取日期」分行（本地记录知道每个码的日期，比脚本输出更完整）
        StringBuilder block = new StringBuilder();
        for (var row : records.recentCodeDates(QUERY_DAYS)) {
            String code = String.valueOf(row.get("redeemCode"));
            if (block.length() > 0) {
                block.append("\n\n");
            }
            block.append("📅 兑换码：")
                    .append(code.length() > 8 ? code.substring(0, 8) + "..." : code)
                    .append("（").append(row.get("claimDate")).append(" 领取）\n")
                    .append(CouponCopy.couponLines(r.coupons()));
        }
        return envelope(String.format(CouponCopy.RECORDS_FOUND, dateRange, block),
                scene("coupon.records", JSONObject.of("items", couponsJson(r.coupons()), "dateRange", dateRange)));
    }

    // ==================== 认证聊天流（M3） ====================

    @Tool("检查美团账号认证状态。用户问「美团绑定/认证状态」时调用。")
    public String checkCouponAuth() {
        if (!settings.enabled()) {
            return envelope(CouponCopy.DISABLED, null);
        }
        String code = auth.check();
        if ("AUTHENTICATED".equals(code)) {
            return envelope(String.format(CouponCopy.AUTH_ACTIVE, auth.pendingPhoneMasked()),
                    scene("coupon.auth_ok", new JSONObject()));
        }
        return authNeededEnvelope(code);
    }

    /** 用户主动提供手机号后调用（Critical Rule #12：不得由系统侧消息触发）。 */
    @Tool("发送美团登录验证码。仅在用户聊天中主动提供 11 位手机号、要求绑定/登录美团时调用。")
    public String startCouponLogin(@P("用户提供的 11 位手机号") String phone) {
        if (!settings.enabled()) {
            return envelope(CouponCopy.DISABLED, null);
        }
        String code = auth.startLogin(phone);
        return switch (code) {
            case "SMS_SENT" -> envelope(String.format(CouponCopy.SMS_SENT, CouponAuthStore.mask(phone)),
                    scene("coupon.sms_sent", JSONObject.of("phoneMasked", CouponAuthStore.mask(phone))));
            case "VERIFY_REQUIRED" -> verifyRequiredEnvelope();
            case "INVALID_PHONE" -> envelope("手机号格式不对，请回复 11 位手机号（例如 13812345678）。", null);
            default -> envelope(CouponCopy.authFailure(CouponResult.fail(code, "")), null);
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
        if ("SMS_SECURITY_VERIFY_REQUIRED".equals(result)) {
            return verifyRequiredEnvelope();
        }
        return envelope(CouponCopy.authFailure(CouponResult.fail(result, "")), null);
    }

    /** 用户回复「继续」且处于安全验证状态后调用：重新发送验证码（无需重新输入手机号——auth-flow 约定）。 */
    @Tool("安全验证完成后重新发送美团登录验证码。仅在上一轮要求用户完成浏览器安全验证、用户回复已完成/继续时调用。")
    public String resendCouponSms() {
        if (!settings.enabled()) {
            return envelope(CouponCopy.DISABLED, null);
        }
        String code = auth.resendAfterVerify();
        if ("SMS_SENT".equals(code)) {
            return envelope(String.format(CouponCopy.SMS_SENT, auth.pendingPhoneMasked()),
                    scene("coupon.sms_sent", JSONObject.of("phoneMasked", auth.pendingPhoneMasked())));
        }
        if ("VERIFY_REQUIRED".equals(code)) {
            return verifyRequiredEnvelope();
        }
        if ("NOT_IN_FLOW".equals(code)) {
            return envelope("当前没有进行中的登录流程。如需绑定，请回复你的 11 位手机号。", null);
        }
        return envelope(CouponCopy.authFailure(CouponResult.fail(code, "")), null);
    }

    // ==================== 场景信封构建 ====================

    /**
     * 认证缺失/失效统一出口（SKILL.md 快速路径顺序：terms 未接受 → 协议声明原文；
     * 已接受但无 token / token 失效 → 登录引导原文，区分表述）。网络类失败不误导登录。
     */
    private String authNeededEnvelope(String authCode) {
        if ("NETWORK_ERROR".equals(authCode) || authCode.startsWith("API_ERROR")
                || "SCRIPT_ERROR".equals(authCode) || "TIMEOUT".equals(authCode)) {
            String reason = CouponCopy.claimFailure(CouponResult.fail(
                    "NETWORK_ERROR".equals(authCode) ? "NETWORK_ERROR" : "TIMEOUT", ""));
            return envelope(reason, scene("coupon.failed", JSONObject.of("errorCode", authCode, "reason", reason)));
        }
        boolean termsAccepted = store.termsAccepted();
        boolean expired = "TOKEN_INVALID".equals(authCode);
        String copy = !termsAccepted ? CouponCopy.TERMS_NOTICE
                : (expired ? CouponCopy.LOGIN_EXPIRED : CouponCopy.LOGIN_PROMPT);
        return envelope(copy, scene("coupon.auth_needed", JSONObject.of(
                "expired", expired,
                "termsAccepted", termsAccepted)));
    }

    /** 安全验证卡（redirectUrl 为空时按 auth-flow 原文提示获取失败）。 */
    private String verifyRequiredEnvelope() {
        String url = auth.redirectUrl();
        if (url == null || url.isBlank()) {
            return envelope(CouponCopy.SMS_SECURITY_VERIFY_LINK_FAIL, null);
        }
        return envelope(String.format(CouponCopy.SMS_SECURITY_VERIFY, url),
                scene("coupon.verify_required", JSONObject.of("redirectUrl", url)));
    }

    // ==================== 信封与解析工具 ====================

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

    /** 当天已领券明细已由查询接口覆盖（ALREADY 分支），此占位移除。 */

    /** 查询日期范围表述（与 CouponRecordStore 查询窗口一致）。 */
    private static String queryDateRange() {
        LocalDate end = LocalDate.now(ZONE);
        return end.minusDays(QUERY_DAYS - 1L).format(QUERY_DATE_FMT) + "~" + end.format(QUERY_DATE_FMT);
    }

    /** 券明细 → 信封 data.items（对齐 format_coupon 字段）。 */
    private static JSONArray couponsJson(List<CouponResult.CouponView> coupons) {
        JSONArray arr = new JSONArray();
        if (coupons == null) {
            return arr;
        }
        for (CouponResult.CouponView c : coupons) {
            arr.add(JSONObject.of("name", c.name(), "amount", c.amount(),
                    "useCondition", c.useCondition(), "validStart", c.validStart(),
                    "validEnd", c.validEnd(), "jumpUrl", c.jumpUrl()));
        }
        return arr;
    }

    /** 落执行记录（每张券一条；失败/已领落单条脚本级记录）。 */
    private void recordCoupon(String status, String errorCode, CouponResult r, long cost, String redeemCode) {
        try {
            if (r != null && !r.coupons().isEmpty()) {
                for (CouponResult.CouponView c : r.coupons()) {
                    records.append(status, errorCode, c, cost, redeemCode);
                }
            } else {
                records.append(status, errorCode, null, cost, redeemCode);
            }
        } catch (Exception e) {
            log.warn("领券记录落库失败（不影响主流程）: {}", e.getMessage());
        }
    }
}
