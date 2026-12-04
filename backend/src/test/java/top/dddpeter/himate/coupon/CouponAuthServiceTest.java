package top.dddpeter.himate.coupon;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 登录认证状态机单测（v1.4 Java 原生引擎）：短信流 / terms 本地落 / 安全验证分支 /
 * 20005 清 token / 红线（未在流程中不能提交验证码）。stub 掉 HTTP 客户端，无外呼。
 */
class CouponAuthServiceTest {

    @TempDir
    Path tempDir;

    /** 可编程 stub：覆写 post 层之外的端点方法。 */
    static class StubClient extends CouponApiClient {
        CouponResult sendSmsResult = CouponResult.ok(true, List.of(), "{}");
        CouponResult verifyResult = CouponResult.verified("ut-t", "138****5678", "{}");
        CouponResult tokenVerifyResult = CouponResult.verified("ut-t", "138****5678", "{}");

        StubClient(CouponSettings settings) {
            super(settings);
        }

        @Override public CouponResult sendSms(String phone, String deviceToken) { return sendSmsResult; }
        @Override public CouponResult verifySms(String phone, String code, String deviceToken) { return verifyResult; }
        @Override public CouponResult tokenVerify(String token) { return tokenVerifyResult; }
    }

    private StubClient client;
    private CouponAuthStore store;
    private CouponAuthService auth;

    @BeforeEach
    void setUp() {
        var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("cfg.db").toAbsolutePath());
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
        top.dddpeter.himate.db.DbConfig.initSchema(jdbc);
        CouponProperties props = new CouponProperties();
        client = new StubClient(new CouponSettings(new top.dddpeter.himate.db.SessionMetaStore(jdbc), props));
        store = new CouponAuthStore(tempDir.resolve("auth-" + System.nanoTime() + ".json"));
        auth = new CouponAuthService(client, store);
    }

    @Test
    void 合法手机号走完整登录流_含协议本地落() {
        assertEquals("INVALID_PHONE", auth.startLogin("12345"));
        assertFalse(store.termsAccepted());
        assertEquals("SMS_SENT", auth.startLogin("13812345678"));
        assertTrue(store.termsAccepted(), "用户输入手机号即视为同意（auth-flow 约定）");
        assertEquals(CouponAuthService.State.SMS_SENT, auth.state());
        assertEquals("138****5678", auth.pendingPhoneMasked());
        assertFalse(store.deviceToken().isBlank(), "发码时应已生成并持久化设备号");
        assertEquals("AUTHENTICATED", auth.verify("246810"));
        assertEquals(CouponAuthService.State.AUTHENTICATED, auth.state());
        assertEquals("ut-t", store.userToken());
    }

    @Test
    void 未进入流程时提交验证码被拒() {
        assertEquals("NOT_IN_FLOW", auth.verify("246810"));
    }

    @Test
    void SMS安全验证分支携带redirectUrl() {
        client.sendSmsResult = new CouponResult(false, false, "SMS_SECURITY_VERIFY_REQUIRED", "",
                List.of(), "{}", "", "", "https://security.meituan.com/verify?id=abc");
        assertEquals("VERIFY_REQUIRED", auth.startLogin("13812345678"));
        assertEquals(CouponAuthService.State.VERIFY_REQUIRED, auth.state());
        assertTrue(auth.redirectUrl().startsWith("https://security.meituan.com"));
        // 安全验证后重发
        client.sendSmsResult = CouponResult.ok(true, List.of(), "{}");
        assertEquals("SMS_SENT", auth.resendAfterVerify());
    }

    @Test
    void check无token时保持未认证() {
        assertEquals("NO_TOKEN", auth.check());
        assertEquals(CouponAuthService.State.UNAUTHENTICATED, auth.state());
    }

    @Test
    void token失效时清user_token保留设备号() {
        store.saveLogin("expired-token", "138****5678", "device-keep");
        client.tokenVerifyResult = CouponResult.fail("TOKEN_INVALID", "{}");
        assertEquals("TOKEN_INVALID", auth.check());
        assertFalse(store.hasToken(), "20005 应清 user_token（auth.py 语义）");
        assertEquals("device-keep", store.deviceToken());
    }

    @Test
    void 网络故障不误判为认证失效() {
        store.saveLogin("ut", "138****5678", "d");
        client.tokenVerifyResult = CouponResult.fail("NETWORK_ERROR", "{}");
        assertEquals("NETWORK_ERROR", auth.check());
        assertTrue(store.hasToken(), "网络故障不清 token");
    }

    @Test
    void verify失败透传验证码错误() {
        assertEquals("SMS_SENT", auth.startLogin("13812345678"));
        client.verifyResult = CouponResult.fail("SMS_VERIFY_CODE_ERROR", "{}");
        assertEquals("SMS_VERIFY_CODE_ERROR", auth.verify("000000"));
        assertFalse(store.hasToken(), "验证失败不写 token");
    }
}
