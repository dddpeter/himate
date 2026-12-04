package top.dddpeter.himate.coupon;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 美团领券接口 Java 原生客户端（PLAN-MEITUAN-COUPON v1.4 决策反转：执行引擎去 Python 化）。
 *
 * <p>协议来源：meituan-coupon 技能 v1.0.34 脚本逐行核对（auth.py/issue.py/query.py/common.py）——
 * 全部为普通 HTTPS POST + JSON，无签名/加密头，可 100% Java 覆盖。错误码映射、券字段格式
 * （format_coupon）、安全验证 redirectUrl 语义与脚本逐项对齐，产出与原执行层相同的
 * {@link CouponResult}，上层（Tools/AuthService/前端）零改动。
 *
 * <p>端点契约（BASE = https://peppermall.meituan.com）：
 * <ul>
 *   <li>POST /eds/claw/login/sms/code/get　{mobile, uuid}；20010 → data.redirectUrl（安全验证）</li>
 *   <li>POST /eds/claw/login/sms/code/verify　{mobile, smsVerifyCode, uuid}；成功 → data.token</li>
 *   <li>POST /eds/claw/login/token/verify?token=…　（token 走 query 参数）；20005 = 失效</li>
 *   <li>POST /eds/standard/equity/pkg/issue/claw　{subChannelCode, token, equityPkgRedeemCode}</li>
 *   <li>POST /eds/standard/equity/pkg/claw/result/query　{subChannelCode, token, equityPkgRedeemCodeList[]}</li>
 * </ul>
 *
 * <p>token 安全（Critical Rule #10）：接口响应 raw 在日志/结果中经 {@link #redact} 脱敏；
 * {@link CouponResult#toString()} 已脱敏。
 */
@Component
public class CouponApiClient {

    private static final Logger log = LoggerFactory.getLogger(CouponApiClient.class);

    private static final String SMS_GET = "/eds/claw/login/sms/code/get";
    private static final String SMS_VERIFY = "/eds/claw/login/sms/code/verify";
    private static final String TOKEN_VERIFY = "/eds/claw/login/token/verify";
    private static final String ISSUE = "/eds/standard/equity/pkg/issue/claw";
    private static final String QUERY = "/eds/standard/equity/pkg/claw/result/query";

    private static final DateTimeFormatter API_DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final CouponSettings settings;
    private final HttpClient http;

    public CouponApiClient(CouponSettings settings) {
        this.settings = settings;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /** 设置访问器（工具层展示/单测使用）。 */
    public CouponSettings settings() {
        return settings;
    }

    // ==================== 认证（auth.py 等价） ====================

    /** 发送验证码。20010 安全验证限流时结果携带 {@link CouponResult#redirectUrl()}（Critical Rule #13）。 */
    public CouponResult sendSms(String phone, String deviceToken) {
        JSONObject body = JSONObject.of("mobile", phone, "uuid", deviceToken);
        JSONObject resp = post(SMS_GET, body, null, phone, deviceToken);
        int code = resp.getIntValue("code", -1);
        if (code == 0) {
            String message = resp.getString("message");
            return new CouponResult(true, false, "", message == null ? "" : message,
                    List.of(), redact(resp.toJSONString(), null, deviceToken), "", "", "");
        }
        String redirectUrl = "";
        if (code == 20010) {
            JSONObject data = resp.getJSONObject("data");
            redirectUrl = data == null ? "" : textOr(data.getString("redirectUrl"), "");
        }
        return authFailure(code, resp, redirectUrl);
    }

    /** 提交验证码。成功返回携带 user_token（= data.token）。 */
    public CouponResult verifySms(String phone, String code, String deviceToken) {
        JSONObject body = JSONObject.of("mobile", phone, "smsVerifyCode", code, "uuid", deviceToken);
        JSONObject resp = post(SMS_VERIFY, body, null, phone, deviceToken);
        int respCode = resp.getIntValue("code", -1);
        if (respCode == 0) {
            JSONObject data = resp.getJSONObject("data");
            String token = data == null ? null : data.getString("token");
            if (token == null || token.isBlank()) {
                return new CouponResult(false, false, "MISSING_TOKEN", "接口返回成功但 data.token 为空",
                        List.of(), redact(resp.toJSONString(), null, deviceToken), "", "", "");
            }
            return new CouponResult(true, false, "", "认证成功",
                    List.of(), redact(resp.toJSONString(), token, deviceToken), token, "", "");
        }
        return authFailure(respCode, resp, "");
    }

    /**
     * 校验 token（token 走 query 参数——auth.py 契约）。
     * code=0 → 有效；20005 → TOKEN_INVALID；其他 → 原码透传（不误判为需登录）。
     */
    public CouponResult tokenVerify(String token) {
        JSONObject resp = post(TOKEN_VERIFY, null, "token=" + token, null, null);
        int code = resp.getIntValue("code", -1);
        if (code == 0) {
            return CouponResult.verified(token, "", redact(resp.toJSONString(), token, null));
        }
        CouponResult fail = authFailure(code, resp, "");
        return new CouponResult(false, false,
                code == 20005 ? "TOKEN_INVALID" : fail.errorCode(), fail.message(),
                List.of(), fail.raw(), "", "", "");
    }

    // ==================== 发券与查询（issue.py / query.py 等价） ====================

    /**
     * 发券。业务错误码映射（issue.py ERROR_MAP）：4009 ACTIVITY_ENDED / 4010 ALREADY_RECEIVED /
     * 4011 QUOTA_EXHAUSTED；券明细按 format_coupon 结构输出到 {@link CouponResult#coupons()}。
     *
     * @param isFirstIssue 由调用方按「当日 redeemCode 是否复用」判定（issue.py 同语义）
     */
    public CouponResult issue(String subChannelCode, String token, String redeemCode, boolean isFirstIssue) {
        JSONObject body = JSONObject.of("subChannelCode", subChannelCode, "token", token,
                "equityPkgRedeemCode", redeemCode);
        JSONObject resp = post(ISSUE, body, null, token, null);
        int code = resp.getIntValue("code", -1);
        if (code == 0) {
            JSONObject data = resp.getJSONObject("data");
            List<CouponResult.CouponView> coupons = data == null
                    ? List.of() : formatCoupons(data.getJSONArray("successEquityList"));
            return new CouponResult(true, isFirstIssue, "", "",
                    coupons, redact(resp.toJSONString(), token, null), "", "", "");
        }
        return issueFailure(code, resp, token);
    }

    /** 查询券记录（redeemCodes 来自本地历史；phone 维度兜底在存储层天然成立——SQLite 历史不随 token 变化失效）。 */
    public CouponResult query(String subChannelCode, String token, List<String> redeemCodes) {
        JSONObject body = JSONObject.of("subChannelCode", subChannelCode, "token", token,
                "equityPkgRedeemCodeList", redeemCodes);
        JSONObject resp = post(QUERY, body, null, token, null);
        int code = resp.getIntValue("code", -1);
        if (code == 0) {
            JSONArray data = resp.getJSONArray("data");
            List<CouponResult.CouponView> coupons = new ArrayList<>();
            if (data != null) {
                for (int i = 0; i < data.size(); i++) {
                    JSONObject item = data.getJSONObject(i);
                    if (item != null) {
                        coupons.addAll(formatCoupons(item.getJSONArray("successEquityList")));
                    }
                }
            }
            return new CouponResult(true, false, "", "",
                    coupons, redact(resp.toJSONString(), token, null), "", "", "");
        }
        return issueFailure(code, resp, token);
    }

    // ==================== 响应映射 ====================

    /** 认证类错误码 → CouponResult（文案与 auth-flow.md 错误码表一致，脚本 message 优先透传）。 */
    private CouponResult authFailure(int code, JSONObject resp, String redirectUrl) {
        String message = textOr(resp.getString("message"), "");
        String error = switch (code) {
            case 20001 -> "SMS_MOBILE_TOKEN_ENCRYPT_FAIL";
            case 20002 -> "SMS_VERIFY_CODE_EXIST";
            case 20003 -> "SMS_VERIFY_CODE_ERROR";
            case 20004 -> "CLAW_USER_NOT_REGISTERED";
            case 20005 -> "TOKEN_EXPIRED_OR_INVALID";
            case 20006 -> "SMS_MOBILE_DAILY_LIMIT";
            case 20007 -> "SMS_DAILY_TOTAL_LIMIT";
            case 20010 -> "SMS_SECURITY_VERIFY_REQUIRED";
            case 99997 -> "SYSTEM_BUSY";
            case 99998 -> "UNKNOWN_ERROR";
            case 99999 -> "INVALID_PARAM";
            default -> "API_ERROR(" + code + ")";
        };
        return new CouponResult(false, false, error, message, List.of(),
                redact(resp.toJSONString(), null, null), "", "", redirectUrl);
    }

    /** 发券/查询类错误码（issue.py ERROR_MAP + 系统错误）。 */
    private CouponResult issueFailure(int code, JSONObject resp, String token) {
        String message = textOr(resp.getString("message"), "");
        String error = switch (code) {
            case 4009 -> "ACTIVITY_ENDED";
            case 4010 -> "ALREADY_RECEIVED";
            case 4011 -> "QUOTA_EXHAUSTED";
            default -> "SYSTEM_ERROR(" + code + ")";
        };
        return new CouponResult(false, false, error, message, List.of(),
                redact(resp.toJSONString(), token, null), "", "", "");
    }

    /** format_coupon 等价移植（common.py）：名称/面额/使用条件/有效期（UTC+8）/跳转链接（+lch）。 */
    private List<CouponResult.CouponView> formatCoupons(JSONArray list) {
        List<CouponResult.CouponView> result = new ArrayList<>();
        if (list == null) {
            return result;
        }
        String lch = settings.lch();
        for (int i = 0; i < list.size(); i++) {
            JSONObject e = list.getJSONObject(i);
            if (e == null) {
                continue;
            }
            int priceLimitType = e.getIntValue("priceLimitType", 1);
            String limitAmount = textOr(e.getString("priceLimitAmountYuanStr"), "");
            String useCondition = switch (priceLimitType) {
                case 1 -> "无门槛";
                case 2, 3 -> "满" + limitAmount + "元可用";
                default -> limitAmount.isBlank() ? "-" : "满" + limitAmount + "元可用";
            };
            result.add(new CouponResult.CouponView(
                    textOr(e.getString("userEquityName"), "-"),
                    textOr(e.getString("discountAmountYuanStr"), ""),
                    useCondition,
                    fmtDate(e.getLong("beginTime")),
                    fmtDate(e.getLong("endTime")),
                    appendLch(textOr(e.getString("jumpUrl"), ""), lch)));
        }
        return result;
    }

    // ==================== HTTP 核心 ====================

    /**
     * POST 一发并解析 {code, message, data} 响应。包内可覆写（单测重定向到本地 HttpServer）。
     *
     * @param body        JSON body（token-verify 为 null：token 走 query）
     * @param query       query 串（可空）
     * @param redactToken 响应脱敏用的 token（可空）
     * @param redactPhone 响应脱敏用的手机号（可空）
     */
    protected JSONObject post(String path, JSONObject body, String query,
                              String redactToken, String redactPhone) {
        String base = settings.baseUrl();
        String url = base + path + (query == null || query.isBlank() ? "" : "?" + query);
        try {
            HttpRequest.Builder rb = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(settings.timeoutSeconds()))
                    .header("Content-Type", "application/json")
                    .POST(body == null
                            ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(body.toJSONString()));
            HttpResponse<String> resp = http.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            String raw = redact(resp.body(), redactToken, redactPhone);
            JSONObject json = JSONObject.parseObject(raw);
            if (json == null) {
                log.warn("领券接口响应解析失败: path={} http={}", path, resp.statusCode());
                return JSONObject.of("code", -1, "message", "响应解析失败");
            }
            return json;
        } catch (Exception e) {
            log.warn("领券接口调用失败: path={} error={}", path, String.valueOf(e.getMessage()));
            return JSONObject.of("code", -1, "message", "网络异常，请检查网络后重试");
        }
    }

    // ==================== 工具 ====================

    /** token/手机号/设备号脱敏的统一出口。 */
    private static String redact(String text, String token, String phone) {
        String out = text == null ? "" : text;
        if (token != null && !token.isBlank() && out.contains(token)) {
            out = out.replace(token, "«REDACTED»");
        }
        if (phone != null && !phone.isBlank() && out.contains(phone)) {
            out = out.replace(phone, "«REDACTED_PHONE»");
        }
        return out;
    }

    /** 毫秒时间戳 → UTC+8 日期（common.py format_timestamp_ms 语义）。 */
    private static String fmtDate(Long tsMs) {
        if (tsMs == null || tsMs <= 0) {
            return "-";
        }
        try {
            return ZonedDateTime.ofInstant(Instant.ofEpochMilli(tsMs), ZONE).format(API_DATE_FMT);
        } catch (Exception e) {
            return String.valueOf(tsMs);
        }
    }

    /** 跳转链接拼 lch 参数（common.py append_lch_param 语义）。 */
    private static String appendLch(String url, String lch) {
        if (lch == null || lch.isBlank() || url == null || url.isBlank()) {
            return url;
        }
        return url + (url.contains("?") ? "&" : "?") + "lch=" + lch;
    }

    private static String textOr(String v, String fallback) {
        return v == null || v.isBlank() ? fallback : v;
    }

    /** 供单测/诊断。 */
    Duration httpTimeout() {
        return Duration.ofSeconds(settings.timeoutSeconds());
    }
}
