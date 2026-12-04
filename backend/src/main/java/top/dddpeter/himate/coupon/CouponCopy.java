package top.dddpeter.himate.coupon;

/**
 * 领券话术模板（PLAN-MEITUAN-COUPON M2）。
 *
 * <p>技能 Critical Rule #1：话术即全部输出——模型的用户侧回复必须逐字使用这里的文案
 * （券明细占位符 %s 由 CouponTools 填充），禁止把内部执行过程讲给用户。
 *
 * <p>TODO(COPY)：当前文案按 PLAN 文档记录的场景 A–E 语义**占位**；技能
 * {@code references/response-copy.md} 迁移到位后必须逐条校准替换。
 */
public final class CouponCopy {

    private CouponCopy() {}

    /** 场景 A：当日首次领券成功（%s = 券明细多行文本）。 */
    public static final String CLAIMED_FIRST =
            "领好啦～今天的券已经到账：\n%s\n记得在有效期内使用哦。";

    /** 场景 A'：当日已有码复用确认（同样展示券明细）。 */
    public static final String CLAIMED_AGAIN =
            "今天的券已经领过了，这是你当前可用的券：\n%s";

    /** 场景 B：当日已领取（ALREADY_RECEIVED 降级——Critical Rule #6 唯一例外，此时查记录并告知）。 */
    public static final String ALREADY_RECEIVED =
            "今天已经领过啦，这是你已领取的券：\n%s\n每天只有一次领券机会，明天再来吧～";

    /** 场景 C：token 缺失/失效 → 引导登录（登录只能用户主动发起——Critical Rule #12）。 */
    public static final String AUTH_NEEDED =
            "还没有绑定美团账号，暂时没法帮你领券。"
                    + "需要的话请直接回复你的 11 位手机号，我来发验证码完成登录"
                    + "（手机号只保存在本机，不会上传）。";

    /** 场景 C'：token 失效（区别于从未登录）。 */
    public static final String AUTH_EXPIRED =
            "之前的美团登录已失效，需要重新认证。"
                    + "请直接回复你的 11 位手机号，我来发验证码（手机号只保存在本机）。";

    /** 场景 C''：验证码已发送。 */
    public static final String SMS_SENT =
            "验证码已发送到 %s，请回复短信中的验证码完成登录。";

    /** 场景 C'''：登录成功。 */
    public static final String AUTH_OK =
            "登录成功！现在可以直接说「帮我领美团券」了。";

    /** 场景 C''''：SMS 安全验证——需浏览器打开 redirect_url（Critical Rule #13：只取脚本输出的 redirect_url）。 */
    public static final String SMS_SECURITY_VERIFY =
            "美团要求先完成一次安全验证，请在浏览器打开下面的链接完成验证，"
                    + "然后回复「继续」：\n%s";

    /** 场景 D：发券失败（Rule #6：立即终止，不查记录、不编造）。 */
    public static final String CLAIM_FAILED =
            "抱歉，这次领券没有成功（%s）。请稍后再试，或回复「美团状态」查看账号情况。";

    /** 场景 D'：功能总闸关闭。 */
    public static final String DISABLED =
            "领券功能当前未开启。可以在右侧「场景」面板里打开美团领券开关后再试。";

    /** 场景 D''：美团协议（terms）未同意，需先确认协议再继续。 */
    public static final String TERMS_REQUIRED =
            "你的美团账号还没有同意领券相关协议，暂时无法继续。"
                    + "建议打开美团 App 确认一下活动协议，然后回复「继续」。";

    /** 场景 E：查询记录（%s = 记录多行文本）。 */
    public static final String RECORDS =
            "这是你近期的领券记录：\n%s";

    /** 场景 E'：查询为空。 */
    public static final String RECORDS_EMPTY =
            "这段时间还没有领过券。想要的话直接说「帮我领美团券」。";

    /** 券明细单行格式（与技能展示格式对齐：名称/面额/有效期分行展示）。 */
    public static String couponLine(CouponResult.CouponView c) {
        StringBuilder sb = new StringBuilder("· ").append(c.name());
        if (c.amount() != null && !c.amount().isBlank()) {
            sb.append("（").append(c.amount()).append("）");
        }
        if (c.expiry() != null && !c.expiry().isBlank()) {
            sb.append("，").append(c.expiry());
        }
        return sb.toString();
    }

    /** 多张券拼多行文本。 */
    public static String couponLines(java.util.List<CouponResult.CouponView> coupons) {
        if (coupons == null || coupons.isEmpty()) {
            return "（无券明细）";
        }
        StringBuilder sb = new StringBuilder();
        for (CouponResult.CouponView c : coupons) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(couponLine(c));
        }
        return sb.toString();
    }
}
