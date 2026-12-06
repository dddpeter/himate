package top.dddpeter.himate.cron;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.BitSet;

/**
 * 定时任务触发描述解析（PLAN-CAPABILITY-UPGRADES 一）：三式 spec，无框架自算下次触发。
 *
 * <ul>
 *   <li>{@code cron:<5字段 crontab>} —— 分 时 日 月 周；支持 * , - /；周 0-7（0/7=周日）</li>
 *   <li>{@code interval:<秒>} —— 固定间隔（≤0 拒绝：会被调度器变成热循环，Octop 踩过）</li>
 *   <li>{@code date:<ISO8601 本地时间>} —— 一次性（如 2026-12-08T09:00:00）</li>
 * </ul>
 *
 * <p>坑（来自 Octop trigger.py 注释的教训）：时区一律用本机时区显式计算，不依赖调度器默认注入；
 * 数字星期 0-7 歧义在此处归一（7→0=周日）。错过策略由 CronManager 决定：循环任务等下一 tick；
 * 一次性任务错过后不再补跑（标 missed 并禁用）。
 */
public final class CronSpec {

    private final BitSet[] fields; // cron 式的 5 字段集合（分 时 日 月 周），其余式为 null
    private final Duration interval;
    private final LocalDateTime date;
    private final String raw;

    private CronSpec(BitSet[] fields, Duration interval, LocalDateTime date, String raw) {
        this.fields = fields;
        this.interval = interval;
        this.date = date;
        this.raw = raw;
    }

    public String raw() {
        return raw;
    }

    /** 是否一次性任务（date 式）。 */
    public boolean oneShot() {
        return date != null;
    }

    /** 解析 spec；非法抛 IllegalArgumentException（提示文案给模型/用户都能看懂）。 */
    public static CronSpec parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("schedule_spec 不能为空（cron:<5字段> / interval:<秒> / date:<ISO8601>）");
        }
        String spec = raw.trim();
        if (spec.startsWith("interval:")) {
            long seconds;
            try {
                seconds = Long.parseLong(spec.substring("interval:".length()).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("interval 秒数非法：" + spec);
            }
            if (seconds <= 0) {
                throw new IllegalArgumentException("interval 必须 > 0 秒（否则会变成热循环）");
            }
            return new CronSpec(null, Duration.ofSeconds(seconds), null, spec);
        }
        if (spec.startsWith("date:")) {
            String iso = spec.substring("date:".length()).trim();
            try {
                return new CronSpec(null, null, LocalDateTime.parse(iso), spec);
            } catch (DateTimeParseException e) {
                throw new IllegalArgumentException("date 需 ISO8601 本地时间（如 2026-12-08T09:00:00）：" + iso);
            }
        }
        if (spec.startsWith("cron:")) {
            String[] parts = spec.substring("cron:".length()).trim().split("\\s+");
            if (parts.length != 5) {
                throw new IllegalArgumentException("cron 式需要 5 个字段（分 时 日 月 周）：" + spec);
            }
            int[][] ranges = {{0, 59}, {0, 23}, {1, 31}, {1, 12}, {0, 7}};
            BitSet[] sets = new BitSet[5];
            for (int i = 0; i < 5; i++) {
                sets[i] = parseFieldSet(parts[i], ranges[i][0], ranges[i][1], i == 4);
            }
            return new CronSpec(sets, null, null, spec);
        }
        throw new IllegalArgumentException("无法识别的 schedule_spec：" + spec + "（需 cron:/interval:/date: 前缀）");
    }

    /** 单字段解析：支持 * , - / 与数字；dow 允许 0-7（7 归一为 0=周日）。 */
    private static BitSet parseFieldSet(String expr, int min, int max, boolean isDow) {
        BitSet set = new BitSet(max + 1);
        for (String part : expr.split(",")) {
            String p = part.trim();
            int step = 1;
            int slash = p.indexOf('/');
            if (slash >= 0) {
                step = Integer.parseInt(p.substring(slash + 1).trim());
                if (step <= 0) {
                    throw new IllegalArgumentException("步长必须 > 0：" + part);
                }
                p = p.substring(0, slash);
            }
            int lo = min;
            int hi = max;
            if (!p.equals("*")) {
                int dash = p.indexOf('-');
                if (dash >= 0) {
                    lo = Integer.parseInt(p.substring(0, dash).trim());
                    hi = Integer.parseInt(p.substring(dash + 1).trim());
                } else {
                    int v = Integer.parseInt(p.trim());
                    lo = v;
                    hi = v;
                }
            }
            if (lo < min || hi > max || lo > hi) {
                throw new IllegalArgumentException("字段越界：" + part + "（允许 " + min + "-" + max + "）");
            }
            for (int v = lo; v <= hi; v += step) {
                set.set(isDow && v == 7 ? 0 : v);
            }
        }
        return set;
    }

    /**
     * 计算严格晚于 {@code after} 的下一次触发时刻（本机时区）。一次性任务已过期返回 null
     * （missed 判定由调用方做）；cron 式向前逐分钟扫描（最多看一年，避免极端 spec 死循环）。
     */
    public Instant nextAfter(Instant after) {
        if (interval != null) {
            return after.plus(interval);
        }
        if (date != null) {
            Instant at = date.atZone(ZoneId.systemDefault()).toInstant();
            return at.isAfter(after) ? at : null;
        }
        LocalDateTime t = LocalDateTime.ofInstant(after, ZoneId.systemDefault())
                .truncatedTo(ChronoUnit.MINUTES);
        for (int i = 0; i < 366 * 24 * 60; i++) {
            t = t.plusMinutes(1);
            if (matches(t)) {
                return t.atZone(ZoneId.systemDefault()).toInstant();
            }
        }
        return null;
    }

    private boolean matches(LocalDateTime t) {
        if (fields == null) {
            return false;
        }
        return fields[0].get(t.getMinute())
                && fields[1].get(t.getHour())
                && fields[2].get(t.getDayOfMonth())
                && fields[3].get(t.getMonthValue())
                && fields[4].get(t.getDayOfWeek().getValue() % 7); // Java 周一=1..周日=7 → 0=周日
    }
}
