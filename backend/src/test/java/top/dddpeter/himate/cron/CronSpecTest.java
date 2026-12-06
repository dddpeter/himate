package top.dddpeter.himate.cron;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CronSpec 解析与下次触发计算单测（PLAN-CAPABILITY-UPGRADES 一）。
 * 触发计算统一用固定基准时刻，避免依赖"当前时间"的脆弱断言。
 */
class CronSpecTest {

    private static final Instant BASE =
            LocalDateTime.of(2026, 12, 8, 10, 30, 0).atZone(ZoneId.systemDefault()).toInstant();

    private static LocalDateTime local(Instant i) {
        return LocalDateTime.ofInstant(i, ZoneId.systemDefault());
    }

    @Test
    void interval式解析与下一次触发() {
        CronSpec spec = CronSpec.parse("interval:3600");
        assertFalse(spec.oneShot());
        assertEquals(BASE.plus(Duration.ofHours(1)), spec.nextAfter(BASE));
    }

    @Test
    void interval非正数拒绝() {
        assertThrows(IllegalArgumentException.class, () -> CronSpec.parse("interval:0"));
        assertThrows(IllegalArgumentException.class, () -> CronSpec.parse("interval:-5"));
        assertThrows(IllegalArgumentException.class, () -> CronSpec.parse("interval:abc"));
    }

    @Test
    void date式解析与过期返回null() {
        CronSpec future = CronSpec.parse("date:2026-12-08T12:00:00");
        assertTrue(future.oneShot());
        assertEquals(LocalDateTime.of(2026, 12, 8, 12, 0), local(future.nextAfter(BASE)));

        // 已过期：nextAfter 返回 null（missed 判定归 CronManager）
        CronSpec past = CronSpec.parse("date:2026-12-01T09:00:00");
        assertNull(past.nextAfter(BASE));
    }

    @Test
    void date式格式非法拒绝() {
        assertThrows(IllegalArgumentException.class, () -> CronSpec.parse("date:明天早上九点"));
    }

    @Test
    void cron式每天九点触发() {
        CronSpec spec = CronSpec.parse("cron:0 9 * * *");
        // 基准 10:30 → 下一次是明天 09:00
        Instant next = spec.nextAfter(BASE);
        assertEquals(LocalDateTime.of(2026, 12, 9, 9, 0), local(next));

        // 08:00 → 当天 09:00
        Instant base2 = LocalDateTime.of(2026, 12, 8, 8, 0).atZone(ZoneId.systemDefault()).toInstant();
        assertEquals(LocalDateTime.of(2026, 12, 8, 9, 0), local(spec.nextAfter(base2)));
    }

    @Test
    void cron式步长与列表字段() {
        // 每 15 分钟（分钟字段 */15）
        CronSpec spec = CronSpec.parse("cron:*/15 * * * *");
        assertEquals(LocalDateTime.of(2026, 12, 8, 10, 45), local(spec.nextAfter(BASE)));

        // 列表：0,30 分
        CronSpec list = CronSpec.parse("cron:0,30 * * * *");
        assertEquals(LocalDateTime.of(2026, 12, 8, 11, 0), local(list.nextAfter(BASE)));

        // 区间：工作时段 9-17 点整点
        CronSpec hours = CronSpec.parse("cron:0 9-17 * * *");
        assertEquals(LocalDateTime.of(2026, 12, 8, 11, 0), local(hours.nextAfter(BASE)));
    }

    @Test
    void cron式星期字段零七归一() {
        // 0 与 7 都应表示周日；2026-12-13 是周日
        CronSpec zero = CronSpec.parse("cron:0 8 * * 0");
        CronSpec seven = CronSpec.parse("cron:0 8 * * 7");
        Instant base = LocalDateTime.of(2026, 12, 10, 12, 0).atZone(ZoneId.systemDefault()).toInstant();
        assertEquals(LocalDateTime.of(2026, 12, 13, 8, 0), local(zero.nextAfter(base)));
        assertEquals(local(zero.nextAfter(base)), local(seven.nextAfter(base)));
    }

    @Test
    void cron式越界与格式非法拒绝() {
        assertThrows(IllegalArgumentException.class, () -> CronSpec.parse("cron:60 * * * *"));
        assertThrows(IllegalArgumentException.class, () -> CronSpec.parse("cron:* 25 * * *"));
        assertThrows(IllegalArgumentException.class, () -> CronSpec.parse("cron:0 9 * *"));
        assertThrows(IllegalArgumentException.class, () -> CronSpec.parse("cron:*/0 * * * *"));
        assertThrows(IllegalArgumentException.class, () -> CronSpec.parse("每周一早上九点"));
        assertThrows(IllegalArgumentException.class, () -> CronSpec.parse("  "));
    }

    @Test
    void cron式一年内无匹配返回null不死循环() {
        // 2 月 30 日：永远不存在，应终止扫描返回 null
        CronSpec impossible = CronSpec.parse("cron:0 9 30 2 *");
        assertNull(impossible.nextAfter(BASE));
    }
}
