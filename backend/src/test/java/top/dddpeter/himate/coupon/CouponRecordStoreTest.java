package top.dddpeter.himate.coupon;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import top.dddpeter.himate.db.DbConfig;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 领券执行记录（SQLite coupon_records）单测。 */
class CouponRecordStoreTest {

    @TempDir
    Path tempDir;

    private CouponRecordStore newStore() {
        var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("t.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new CouponRecordStore(jdbc);
    }

    @Test
    void 追加与近15天查询() {
        CouponRecordStore store = newStore();
        store.append("SUCCESS", "", new CouponResult.CouponView("外卖红包", "8", "无门槛", "2026-12-04", "2026-12-11", ""), 120, "rc-today");
        store.appendSimple("FAILED", "TIMEOUT", 30000);

        List<Map<String, Object>> items = store.recentDays(15);
        assertEquals(2, items.size());
        // 倒序：后写在前
        assertEquals("FAILED", items.get(0).get("status"));
        assertEquals("SUCCESS", items.get(1).get("status"));
        assertEquals("8", items.get(1).get("amount"));
    }

    @Test
    void 今日已领判断() {
        CouponRecordStore store = newStore();
        assertFalse(store.hasTodaySuccess());
        store.appendSimple("FAILED", "TIMEOUT", 1);
        assertFalse(store.hasTodaySuccess(), "失败不算已领");
        store.append("ALREADY", "ALREADY_RECEIVED",
                new CouponResult.CouponView("外卖红包", "8", "无门槛", "", "", ""), 1, "rc-already");
        assertTrue(store.hasTodaySuccess(), "ALREADY 视为当日已完成");
    }

    @Test
    void 建表幂等可重复初始化() {
        CouponRecordStore store = newStore();
        store.append("SUCCESS", "", new CouponResult.CouponView("a", "", "", "", "", ""), 1, "");
        // 重复跑 schema 不应报错、不丢数据
        var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("t.db").toAbsolutePath());
        DbConfig.initSchema(new JdbcTemplate(ds));
        assertEquals(1, store.recentDays(15).size());
    }
}
