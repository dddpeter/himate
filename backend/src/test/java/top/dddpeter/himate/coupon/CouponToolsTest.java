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
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CouponTools 单测（v1.4 Java 原生引擎）：场景信封协议结构 + 领券主流程分支
 * （首次/重复/已领/失败/无凭证/网络故障/总闸关闭/查询 D/E）。HTTP 层 stub，无外呼。
 */
class CouponToolsTest {

    @TempDir
    Path tempDir;

    static final CouponResult.CouponView STUB_COUPON = new CouponResult.CouponView(
            "外卖红包", "8", "无门槛", "2026-12-04", "2026-12-11", "https://x.meituan.com/1");

    /** 可编程 stub：预置每个用例的接口行为。 */
    static class StubClient extends CouponApiClient {
        CouponResult issueResult = CouponResult.ok(true, List.of(STUB_COUPON), "{}");
        CouponResult queryResult = CouponResult.ok(false, List.of(STUB_COUPON), "{}");
        CouponResult tokenVerifyResult = CouponResult.verified("ut-stub-token", "138****5678", "{}");
        final AtomicReference<String> issuedCode = new AtomicReference<>("");

        StubClient(CouponSettings settings) {
            super(settings);
        }

        @Override public CouponResult issue(String subChannelCode, String token, String redeemCode, boolean first) {
            issuedCode.set(redeemCode);
            return new CouponResult(issueResult.success(), first && issueResult.isFirstIssue(),
                    issueResult.errorCode(), issueResult.message(), issueResult.coupons(),
                    issueResult.raw(), "", "", issueResult.redirectUrl());
        }

        @Override public CouponResult query(String subChannelCode, String token, List<String> redeemCodes) {
            return queryResult;
        }

        @Override public CouponResult tokenVerify(String token) {
            return "expired-token".equals(token)
                    ? CouponResult.fail("TOKEN_INVALID", "{}")
                    : tokenVerifyResult;
        }
    }

    private StubClient client;
    private CouponAuthStore store;
    private CouponRecordStore records;
    private CouponTools tools;

    @BeforeEach
    void setUp() {
        client = new StubClient(newSettings(true));
        store = new CouponAuthStore(tempDir.resolve("auth-" + System.nanoTime() + ".json"));
        records = new CouponRecordStore(new JdbcTemplate(simpleDs("records.db")));
        store.saveLogin("ut-stub-token", "138****5678", "device-1");
        store.setTermsAccepted(true);
        tools = new CouponTools(client.settings(), client, store,
                new CouponAuthService(client, store), records);
    }

    private CouponSettings newSettings(boolean enabled) {
        var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("cfg-" + System.nanoTime() + ".db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        CouponProperties props = new CouponProperties();
        props.setEnabled(enabled);
        props.setSubChannelCode("ch-test");
        return new CouponSettings(new SessionMetaStore(jdbc), props);
    }

    private org.springframework.jdbc.datasource.SimpleDriverDataSource simpleDs(String name) {
        var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve(name).toAbsolutePath());
        DbConfig.initSchema(new JdbcTemplate(ds));
        return ds;
    }

    private CouponTools with(StubClient c) {
        return new CouponTools(c.settings(), c, store, new CouponAuthService(c, store), records);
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
        JSONObject o = JSONObject.parseObject(CouponTools.envelope("纯文案", null));
        assertEquals("纯文案", o.getString("copy"));
        assertNull(o.getJSONObject("scene"));
    }

    @Test
    void 首次领券成功_场景A话术与码落库() {
        String s = tools.claimCoupon();
        JSONObject o = JSONObject.parseObject(s);
        assertTrue(o.getString("copy").contains("领取成功"), o.getString("copy"));
        assertTrue(o.getString("copy").contains("外卖红包"), o.getString("copy"));
        assertEquals("coupon.claimed", o.getJSONObject("scene").getString("type"));
        assertEquals("first", o.getJSONObject("scene").getJSONObject("data").getString("status"));
        assertTrue(records.hasTodaySuccess());
        String code = records.todayRedeemCode();
        assertTrue(code.matches("[0-9a-f]{32}"), "领券码应为 MD5 hex: " + code);
        assertEquals(code, client.issuedCode.get(), "接口应使用该码");
    }

    @Test
    void 当日复用码时is_first_issue为false_场景B话术() {
        // 先领一次落码
        tools.claimCoupon();
        String reused = records.todayRedeemCode();
        // 再领：复用当日码 → is_first_issue=false → 场景 B
        client.issueResult = CouponResult.ok(false, List.of(STUB_COUPON), "{}");
        String s = tools.claimCoupon();
        JSONObject o = JSONObject.parseObject(s);
        assertTrue(o.getString("copy").contains("已经领取过"), o.getString("copy"));
        assertEquals(reused, client.issuedCode.get(), "当日必须复用同一码（Critical Rule #8）");
        assertEquals("again", o.getJSONObject("scene").getJSONObject("data").getString("status"));
    }

    @Test
    void ALREADY_RECEIVED降级查询当天记录() {
        client.issueResult = new CouponResult(false, false, "ALREADY_RECEIVED",
                "你今天已经通过小美领取过美团权益了，明天再来哦～", List.of(), "{}", "", "", "");
        String s = tools.claimCoupon();
        JSONObject o = JSONObject.parseObject(s);
        assertTrue(o.getString("copy").contains("已经通过小美领取过"), o.getString("copy"));
        assertTrue(o.getString("copy").contains("今天已领取的券"), o.getString("copy"));
        assertEquals("coupon.already", o.getJSONObject("scene").getString("type"));
    }

    @Test
    void 发券失败立即终止用官方文案() {
        client.issueResult = CouponResult.fail("ACTIVITY_ENDED", "{}");
        JSONObject o = JSONObject.parseObject(tools.claimCoupon());
        assertTrue(o.getString("copy").contains("活动已结束"), o.getString("copy"));
        assertEquals("coupon.failed", o.getJSONObject("scene").getString("type"));
    }

    @Test
    void 无token引导登录不发短信() {
        store.logout();
        JSONObject o = JSONObject.parseObject(tools.claimCoupon());
        assertTrue(o.getString("copy").contains("手机号"), o.getString("copy"));
        assertTrue(o.getString("copy").contains("仅保存在本地"), o.getString("copy"));
        assertEquals("coupon.auth_needed", o.getJSONObject("scene").getString("type"));
    }

    @Test
    void token失效区分表述() {
        client.tokenVerifyResult = CouponResult.fail("TOKEN_INVALID", "{}");
        JSONObject o = JSONObject.parseObject(tools.claimCoupon());
        assertTrue(o.getString("copy").contains("失效"), o.getString("copy"));
    }

    @Test
    void 协议未接受时展示官方声明原文() {
        // 清掉 setUp 里隐含的登录态，协议也未接受
        store.logout();
        store.setTermsAccepted(false);
        JSONObject o = JSONObject.parseObject(tools.claimCoupon());
        assertTrue(o.getString("copy").contains("美团红包助手"), o.getString("copy"));
        assertTrue(o.getString("copy").contains("Skill服务使用规则"), o.getString("copy"));
        assertEquals(Boolean.FALSE, o.getJSONObject("scene").getJSONObject("data").getBoolean("termsAccepted"));
    }

    @Test
    void 总闸关闭返回引导文案无卡片() {
        CouponTools disabled = new CouponTools(newSettings(false), client, store,
                new CouponAuthService(client, store), records);
        JSONObject o = JSONObject.parseObject(disabled.claimCoupon());
        assertTrue(o.getString("copy").contains("未开启"), o.getString("copy"));
        assertNull(o.getJSONObject("scene"));
    }

    @Test
    void 认证查询_已登录返回auth_ok() {
        JSONObject o = JSONObject.parseObject(tools.checkCouponAuth());
        assertTrue(o.getString("copy").contains("已登录"), o.getString("copy"));
        assertEquals("coupon.auth_ok", o.getJSONObject("scene").getString("type"));
    }

    @Test
    void 认证查询_未登录引导手机号() {
        store.logout();
        JSONObject o = JSONObject.parseObject(tools.checkCouponAuth());
        assertTrue(o.getString("copy").contains("手机号"), o.getString("copy"));
        assertEquals("coupon.auth_needed", o.getJSONObject("scene").getString("type"));
    }

    @Test
    void 查询记录_场景E无记录话术() {
        String s = tools.queryCouponHistory();
        JSONObject o = JSONObject.parseObject(s);
        assertTrue(o.getString("copy").contains("暂无领券记录"), o.getString("copy"));
        assertEquals("coupon.records", o.getJSONObject("scene").getString("type"));
    }

    @Test
    void 查询记录_场景D含兑换码与领取日期() {
        // 先领一次落码
        tools.claimCoupon();
        client.queryResult = CouponResult.ok(false, List.of(STUB_COUPON), "{}");
        String s = tools.queryCouponHistory();
        JSONObject o = JSONObject.parseObject(s);
        assertTrue(o.getString("copy").contains("领券记录"), o.getString("copy"));
        String code = records.todayRedeemCode();
        assertTrue(o.getString("copy").contains(code.substring(0, 8) + "..."), o.getString("copy"));
        assertTrue(o.getString("copy").contains("领取）"), o.getString("copy"));
    }
}
