package top.dddpeter.himate.coupon;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 领券执行记录（SQLite {@code coupon_records}）。
 *
 * <p>每次脚本执行落一条（成功/已领/失败都记），供场景中心查询近 N 天记录与
 * 「今日是否已领」判断。写入失败绝不影响领券主流程。
 */
@Component
public class CouponRecordStore {

    private static final Logger log = LoggerFactory.getLogger(CouponRecordStore.class);
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    /** 时区固定上海（技能 Critical Rule #15：每日一码按国内自然日）。 */
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final JdbcTemplate jdbc;

    public CouponRecordStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 追加一条记录（单条券；一次领到多张时逐条落；redeemCode 用于当日码复用与查询）。 */
    public void append(String status, String errorCode, CouponResult.CouponView coupon,
                       long durationMs, String redeemCode) {
        try {
            String expiry = "";
            if (coupon != null) {
                expiry = coupon.validEnd().isBlank()
                        ? coupon.validStart()
                        : (coupon.validStart().isBlank() ? coupon.validEnd()
                                : coupon.validStart() + "~" + coupon.validEnd());
            }
            jdbc.update("""
                    INSERT INTO coupon_records (claim_date, coupon_name, amount, expiry, status, error_code,
                            duration_ms, redeem_code, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    today(),
                    coupon == null ? "（未知券）" : coupon.name(),
                    coupon == null ? "" : coupon.amount(),
                    expiry,
                    status, errorCode == null ? "" : errorCode, durationMs,
                    redeemCode == null ? "" : redeemCode, System.currentTimeMillis());
        } catch (Exception e) {
            log.warn("领券记录写入失败（不影响执行结果）: {}", e.getMessage());
        }
    }

    /** 脚本级记录（无券明细，如失败/异常）。 */
    public void appendSimple(String status, String errorCode, long durationMs) {
        append(status, errorCode, null, durationMs, "");
    }

    /**
     * 当日已成功落库的领券码（issue.py「每天一码复用」语义：存在即复用且 is_first_issue=false；
     * 不存在则新生成）。同时作为 phone 维度兜底的天然替代——本表不绑 token，重新登录后历史仍可查。
     */
    public String todayRedeemCode() {
        try {
            return jdbc.queryForObject(
                    "SELECT redeem_code FROM coupon_records WHERE claim_date = ? AND status = 'SUCCESS'"
                            + " AND redeem_code != '' "
                            + "ORDER BY id DESC LIMIT 1",
                    String.class, today());
        } catch (Exception empty) {
            return "";
        }
    }

    /** 近 N 天全部领券码（去重保序，查询接口入参）。 */
    public List<String> recentRedeemCodes(int days) {
        List<String> codes = new java.util.ArrayList<>();
        for (Map<String, Object> row : recentCodeDates(days)) {
            codes.add(String.valueOf(row.get("redeemCode")));
        }
        return codes;
    }

    /** 近 N 天「领券码 → 领取日期」对应（场景 D 话术按码分行展示）。 */
    public List<Map<String, Object>> recentCodeDates(int days) {
        int safe = Math.max(1, Math.min(90, days));
        String since = LocalDate.now(ZONE).minusDays(safe - 1L).format(DATE_FMT);
        try {
            return jdbc.query("""
                    SELECT redeem_code, MIN(claim_date) AS claim_date
                    FROM coupon_records
                    WHERE claim_date >= ? AND status = 'SUCCESS' AND redeem_code != ''
                    GROUP BY redeem_code
                    ORDER BY claim_date DESC, redeem_code""",
                    (rs, i) -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("redeemCode", rs.getString("redeem_code"));
                        m.put("claimDate", rs.getString("claim_date"));
                        return m;
                    }, since);
        } catch (Exception e) {
            log.warn("查询领券码对应关系失败: {}", e.getMessage());
            return List.of();
        }
    }

    /** 今日（Asia/Shanghai 自然日）是否已有成功/已领记录。 */
    public boolean hasTodaySuccess() {
        try {
            Integer n = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM coupon_records WHERE claim_date = ? AND status IN ('SUCCESS','ALREADY')",
                    Integer.class, today());
            return n != null && n > 0;
        } catch (Exception e) {
            log.warn("查询今日领券状态失败: {}", e.getMessage());
            return false;
        }
    }

    /** 近 N 天记录（倒序，供场景中心展示）。 */
    public List<Map<String, Object>> recentDays(int days) {
        int safe = Math.max(1, Math.min(90, days));
        String since = LocalDate.now(ZONE).minusDays(safe - 1L).format(DATE_FMT);
        try {
            return jdbc.query("""
                    SELECT id, claim_date, coupon_name, amount, expiry, status, error_code, duration_ms, created_at
                    FROM coupon_records WHERE claim_date >= ? ORDER BY id DESC LIMIT 200""",
                    (rs, i) -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("id", rs.getLong("id"));
                        m.put("claimDate", rs.getString("claim_date"));
                        m.put("name", rs.getString("coupon_name"));
                        m.put("amount", rs.getString("amount"));
                        m.put("expiry", rs.getString("expiry"));
                        m.put("status", rs.getString("status"));
                        m.put("errorCode", rs.getString("error_code"));
                        m.put("durationMs", rs.getLong("duration_ms"));
                        m.put("createdAt", rs.getLong("created_at"));
                        return m;
                    }, since);
        } catch (Exception e) {
            log.warn("查询领券记录失败: {}", e.getMessage());
            return List.of();
        }
    }

    private static String today() {
        return LocalDate.now(ZONE).format(DATE_FMT);
    }
}
