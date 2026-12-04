package top.dddpeter.himate.coupon;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.SessionMetaStore;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CouponTools 单测：场景信封协议结构 + 领券主流程分支（成功/已领/失败/无凭证/关闭）。
 * runner/auth/records 全部走 stub，不依赖真实脚本。每个用例独立 SQLite（app_config
 * 是持久化的，共享库会让开关状态串测试）。
 */
class CouponToolsTest {

    @TempDir
    Path tempDir;

    /** 可编程 stub：预置每个用例的脚本行为。 */
    static class StubRunner extends CouponScriptRunner {
        CouponResult tokenVerify = CouponResult.ok(true, List.of(), "{}");
        CouponResult termsResult = CouponResult.ok(true, List.of(), "{}");
        CouponResult issueResult = CouponResult.ok(true,
                List.of(new CouponResult.CouponView("外卖红包", "¥8", "7天内有效")), "{}");
        CouponResult queryResult = CouponResult.ok(false,
                List.of(new CouponResult.CouponView("外卖红包", "¥8", "7天内有效")), "{}");

        StubRunner(CouponSettings settings) {
            super(settings);
        }

        @Override public CouponResult tokenVerify() { return tokenVerify; }
        @Override public CouponResult termsCheck() { return termsResult; }
        @Override public CouponResult issue(String token, String phoneMasked) { return issueResult; }
        @Override public CouponResult queryByToken(String token) { return queryResult; }
        @Override public String readUserToken() { return "ut-stub-token"; }
        @Override public String readPhoneMasked() { return "138****5678"; }
    }

    private CouponTools tools;
    private CouponRecordStore records;

    @BeforeEach
    void setUp() {
        StubRunner runner = new StubRunner(newSettings(true));
        records = new CouponRecordStore(new JdbcTemplate(simpleDs("records.db")));
        tools = new CouponTools(runner.settings(), runner, new CouponAuthService(runner), records);
    }

    /** 独立 SQLite + 指定开关状态的设置（app_config 持久化，库名必须唯一）。 */
    private CouponSettings newSettings(boolean enabled) {
        var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("cfg-" + System.nanoTime() + ".db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        CouponProperties props = new CouponProperties();
        props.setEnabled(enabled);
        props.setAuthFile(tempDir.resolve("tokens.json").toString());
        return new CouponSettings(new SessionMetaStore(jdbc), props);
    }

    private org.springframework.jdbc.datasource.SimpleDriverDataSource simpleDs(String name) {
        var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve(name).toAbsolutePath());
        DbConfig.initSchema(new JdbcTemplate(ds));
        return ds;
    }

    @Test
    void 信封结构_含scene() {
        String s = CouponTools.envelope("你好",
                CouponTools.scene("coupon.claimed", JSONObject.of("items", List.of())));
        JSONObject o = JSONObject.parseObject(s);
        assertEquals("你好", o.getString("copy"));
        assertEquals("coupon.claimed", o.getJSONObject("scene").getString("type"));
        assertNotNull(o.getJSONObject("scene").getJSONObject("data"));
    }

    @Test
    void 信封结构_无scene时只发copy() {
        String s = CouponTools.envelope("纯文案", null);
        JSONObject o = JSONObject.parseObject(s);
        assertEquals("纯文案", o.getString("copy"));
        assertNull(o.getJSONObject("scene"));
    }

    @Test
    void 领券成功返回claimed卡与话术() {
        String s = tools.claimCoupon();
        JSONObject o = JSONObject.parseObject(s);
        assertTrue(o.getString("copy").contains("领好啦"), o.getString("copy"));
        assertTrue(o.getString("copy").contains("外卖红包"));
        assertEquals("coupon.claimed", o.getJSONObject("scene").getString("type"));
        assertEquals("first", o.getJSONObject("scene").getJSONObject("data").getString("status"));
        assertTrue(records.hasTodaySuccess(), "成功后应落执行记录");
    }

    @Test
    void 已领取时降级查询并告知() {
        StubRunner runner = new StubRunner(newSettings(true));
        runner.issueResult = CouponResult.fail("ALREADY_RECEIVED", "{}");
        CouponTools t = new CouponTools(runner.settings(), runner,
                new CouponAuthService(runner), records);
        String s = t.claimCoupon();
        JSONObject o = JSONObject.parseObject(s);
        assertTrue(o.getString("copy").contains("已经领过"), o.getString("copy"));
        assertEquals("coupon.already", o.getJSONObject("scene").getString("type"));
    }

    @Test
    void 发券失败立即终止不冒充() {
        StubRunner runner = new StubRunner(newSettings(true));
        runner.issueResult = CouponResult.fail("SCRIPT_ERROR", "boom");
        CouponTools t = new CouponTools(runner.settings(), runner,
                new CouponAuthService(runner), records);
        String s = t.claimCoupon();
        JSONObject o = JSONObject.parseObject(s);
        assertTrue(o.getString("copy").contains("没有成功"), o.getString("copy"));
        assertEquals("coupon.failed", o.getJSONObject("scene").getString("type"));
    }

    @Test
    void 无token引导登录不发短信() {
        StubRunner runner = new StubRunner(newSettings(true));
        runner.tokenVerify = CouponResult.fail("NO_TOKEN", "");
        CouponTools t = new CouponTools(runner.settings(), runner,
                new CouponAuthService(runner), records);
        String s = t.claimCoupon();
        JSONObject o = JSONObject.parseObject(s);
        assertTrue(o.getString("copy").contains("11 位手机号"), o.getString("copy"));
        assertEquals("coupon.auth_needed", o.getJSONObject("scene").getString("type"));
        assertEquals(Boolean.FALSE, o.getJSONObject("scene").getJSONObject("data").getBoolean("expired"));
    }

    @Test
    void 总闸关闭返回引导文案无卡片() {
        StubRunner disabledRunner = new StubRunner(newSettings(false));
        CouponTools t = new CouponTools(disabledRunner.settings(), disabledRunner,
                new CouponAuthService(disabledRunner), records);
        String s = t.claimCoupon();
        JSONObject o = JSONObject.parseObject(s);
        assertTrue(o.getString("copy").contains("未开启"), o.getString("copy"));
        assertNull(o.getJSONObject("scene"));
    }
}
