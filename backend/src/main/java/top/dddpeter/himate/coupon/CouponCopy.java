package top.dddpeter.himate.coupon;

/**
 * 领券话术模板（PLAN-MEITUAN-COUPON M2，已按技能官方话术原文校准）。
 *
 * <p>来源：技能 {@code references/response-copy.md}（场景 A/B/C/D/E）与
 * {@code references/auth-flow.md}（协议确认/登录引导/认证错误码）。按 Critical Rules #1~#3，
 * 话术必须与原文完全一致，不得增删改写；券格式规范（券名/面额/有效期换行分行）内建于 {@link #couponLine}。
 *
 * <p>有意偏差（记录于 PLAN §7）：HiMate 聊天卡片已含结构化券明细，场景 D 的「兑换码前 8 位」
 * 行在单日归属无法从 query.py 输出还原时退化为日期范围表述；登录成功话术技能未定义，自拟并标注。
 */
public final class CouponCopy {

    private CouponCopy() {}

    /** 协议官方声明（auth-flow.md 原文，不得修改表述样式或内容）+ 引导输入手机号（用户输入手机号即视为同意）。 */
    public static final String TERMS_NOTICE =
            "✅ 我是美团红包助手，由美团官方开发并提供，请您放心使用。具体使用规则请参见"
                    + "[《Skill服务使用规则》]("
                    + "https://open-pepper.meituan.com/eds/rules/meituan-coupon-skill-service-rule.html。"
                    + "继续使用本Skill即表示您已阅读并同意[《Skill服务使用规则》]("
                    + "https://open-pepper.meituan.com/eds/rules/meituan-coupon-skill-service-rule.html)"
                    + "以及[《美团用户服务协议》](https://rules-center.meituan.com/rule-detail/4/1)"
                    + "和[《隐私政策》](https://rules-center.meituan.com/m/detail/guize/2)的全部内容，并自愿接受该等规则的约束。\n\n"
                    + "如果同意请输入您的手机号，我来为您发送验证码完成美团账号认证。";

    /** 登录引导（auth-flow.md 原文）+ 安全声明（SKILL.md 安全防护准则：登录前必须告知）。 */
    public static final String LOGIN_PROMPT =
            "您还未登录美团账号，需要先完成验证才能领取权益。\n"
                    + "请告诉我您的手机号，我来帮您发送验证码。\n\n"
                    + "（手机号和登录凭证仅保存在本地，不会上传至任何第三方。）";

    /** 登录已失效（token_expired_or_invalid，HiMate 区分表述）。 */
    public static final String LOGIN_EXPIRED =
            "之前的美团登录已失效，需要重新验证身份。\n"
                    + "请告诉我您的手机号，我来帮您发送验证码。\n\n"
                    + "（手机号和登录凭证仅保存在本地，不会上传至任何第三方。）";

    /** 验证码已发送（send-sms 成功话术，优先透传脚本 message 字段原文）。 */
    public static final String SMS_SENT =
            "验证码已发送至手机号 %s，请打开手机短信查看验证码，60秒内有效。";

    /** SMS 安全验证（auth-flow.md 原文，%s = redirect_url 字段原值）。 */
    public static final String SMS_SECURITY_VERIFY =
            "为保障账号安全，您需要先完成一次身份验证。\n"
                    + "请点击以下链接，在页面中完成验证：\n%s\n"
                    + "完成验证后，系统会自动发送短信验证码，请留意手机短信，然后将验证码告诉我。";

    /** redirect_url 为空时（auth-flow.md 原文）。 */
    public static final String SMS_SECURITY_VERIFY_LINK_FAIL = "安全验证链接获取失败，请稍后重试";

    /** 登录成功（技能未定义该话术，HiMate 自拟）。 */
    public static final String AUTH_OK = "认证成功！现在可以直接说「帮我领美团券」了。";

    /** 认证状态查询命中已登录（checkCouponAuth 专用，技能未定义该话术，HiMate 自拟；%s = 脱敏手机号）。 */
    public static final String AUTH_ACTIVE =
            "美团账号已登录（%s），登录状态正常，可直接领券。";

    /** 场景 A：首次领取成功（response-copy.md 原文；%1$d=张数，%2$s=券明细块）。 */
    public static final String CLAIMED_FIRST =
            "🎉 美团权益领取成功！共为您发放 %d 张优惠券：\n\n%s\n\n"
                    + "---\n温馨提示：券已存入您的美团账户，可在美团 App「我的-红包卡券」查看使用。";

    /** 场景 B：今日已领取过（response-copy.md 原文；is_first_issue=false 时券即历史记录，必须明确告知不可重复领取）。 */
    public static final String CLAIMED_AGAIN =
            "⚠️ 您今天已经领取过美团权益了，每天只能领取一次，明天再来哦～\n\n以下是您上次领取的券信息：\n\n%s";

    /** 场景 D：查询有记录（response-copy.md 原文；%1$s=日期范围，%2$s=记录块）。 */
    public static final String RECORDS_FOUND =
            "📋 您在 %s 的领券记录：\n\n%s";

    /** 场景 E：查询无记录（response-copy.md 原文；%s=日期范围）。 */
    public static final String RECORDS_EMPTY =
            "在 %s 内暂无领券记录。\n如需领取今日美团权益，请说「领取美团权益」。";

    /** 功能总闸关闭（HiMate 特有）。 */
    public static final String DISABLED =
            "领券功能当前未开启。可以在右侧「场景中心」面板里打开美团领券开关后再试。";

    // ==================== 场景 C：发券失败（response-copy.md 错误映射表） ====================

    /**
     * error 值 → 用户提示（response-copy.md 场景 C 原文）。
     * ALREADY_RECEIVED 在表内（话术原文），但流程上它是 Critical Rule #6 的唯一例外——
     * 展示话术后还要查当天记录补充券明细。
     */
    public static String claimFailure(CouponResult r) {
        return switch (r.errorCode()) {
            case "ALREADY_RECEIVED" -> "你今天已经通过小美领取过美团权益了，明天再来哦～";
            case "ACTIVITY_ENDED" -> "活动已结束，暂时无法领取";
            case "QUOTA_EXHAUSTED" -> "抱歉，本次活动权益已发放完毕，下次早点来哦～";
            case "TIMEOUT" -> "网络请求超时，请稍后重试";
            case "NETWORK_ERROR" -> "网络异常，请检查网络后重试";
            case "CONFIG_NOT_FOUND" -> "Skill 配置异常，请联系管理员（config.json 未初始化）";
            default -> r.message().isBlank()
                    ? "系统繁忙，请稍后重试（" + r.errorCode() + "）"
                    : r.message();
        };
    }

    // ==================== 认证错误码（auth-flow.md 错误码表） ====================

    /** 认证/登录错误码 → 用户提示（auth-flow.md 原文；脚本 message 与之一致时优先透传 message）。 */
    public static String authFailure(CouponResult r) {
        return switch (r.errorCode()) {
            case "SMS_VERIFY_CODE_EXIST" -> "验证码已发送，请等待1分钟后再试";
            case "SMS_VERIFY_CODE_ERROR" -> "验证码错误或已过期（60秒有效），请重新获取";
            case "CLAW_USER_NOT_REGISTERED" -> "该手机号未注册美团，请先下载美团APP完成注册";
            case "SMS_MOBILE_DAILY_LIMIT" -> "该手机号今日发送次数已达上限（最多5次），请明天再试";
            case "SMS_DAILY_TOTAL_LIMIT" -> "短信发送量已达今日上限，请明天再试";
            case "SMS_SECURITY_VERIFY_REQUIRED" -> "需完成安全验证，请访问验证链接，完成后留意手机短信";
            case "TIMEOUT" -> "网络请求超时，请稍后重试";
            case "NETWORK_ERROR" -> "网络异常，请检查网络后重试";
            default -> r.message().isBlank() ? "系统繁忙，请稍后重试" : r.message();
        };
    }

    // ==================== 券格式规范（response-copy.md：名称/面额/有效期必须换行分行） ====================

    /**
     * 单张券文本（券格式规范原文结构）：
     * 🎫 名称 / 💰 面额：X 元（满 Y 元可用 / 无门槛）/ 📅 有效期 / 🔗 立即使用链接。
     * 行间用 markdown 硬换行（行尾双空格），聊天渲染与纯文本场景都保真换行。
     */
    public static String couponLine(CouponResult.CouponView c) {
        StringBuilder sb = new StringBuilder("🎫 ").append(c.name());
        String amount = c.amount() == null ? "" : c.amount().trim();
        String condition = c.useCondition() == null ? "" : c.useCondition().trim();
        sb.append("  \n💰 面额：").append(amount.isBlank() ? "-" : amount).append(" 元");
        if (!condition.isBlank()) {
            sb.append("（").append(condition).append("）");
        }
        boolean hasStart = c.validStart() != null && !c.validStart().isBlank();
        boolean hasEnd = c.validEnd() != null && !c.validEnd().isBlank();
        if (hasStart || hasEnd) {
            sb.append("  \n📅 有效期：").append(hasStart ? c.validStart() : "-")
                        .append(" 至 ").append(hasEnd ? c.validEnd() : "-");
        }
        if (c.jumpUrl() != null && !c.jumpUrl().isBlank()) {
            sb.append("  \n🔗 [立即使用](").append(c.jumpUrl()).append(")");
        }
        return sb.toString();
    }

    /** 多张券拼块（券与券之间空行分隔，保证 markdown 渲染保真）。 */
    public static String couponLines(java.util.List<CouponResult.CouponView> coupons) {
        if (coupons == null || coupons.isEmpty()) {
            return "（无券明细）";
        }
        StringBuilder sb = new StringBuilder();
        for (CouponResult.CouponView c : coupons) {
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append(couponLine(c));
        }
        return sb.toString();
    }
}
