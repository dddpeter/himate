package top.dddpeter.himate.coupon;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.SessionMetaStore;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 登录认证状态机单测：短信流 / 安全验证分支 / 协议分支 / 红线（未在流程中不能提交验证码）。
 * 用覆写 CouponScriptRunner 的 stub，不依赖真实脚本。
 */
class CouponAuthServiceTest {

    @TempDir
    Path tempDir;

    /** 可编程 stub：每个用例注入自己的脚本行为。 */
    static class StubRunner extends CouponScriptRunner {
        CouponResult tokenVerify = CouponResult.fail("NO_TOKEN", "");
        CouponResult sendSmsResult = CouponResult.ok(true, List.of(), "");
        CouponResult verifyResult = CouponResult.ok(true, List.of(), "");
        CouponResult termsResult = CouponResult.ok(true, List.of(), "");

        StubRunner(Path tempDir) {
            super(newSettings(tempDir));
        }

        static CouponSettings newSettings(Path tempDir) {
            var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(new org.sqlite.JDBC(),
                    "jdbc:sqlite:" + tempDir.resolve("s.db").toAbsolutePath());
            var jdbc = new JdbcTemplate(ds);
            DbConfig.initSchema(jdbc);
            return new CouponSettings(new SessionMetaStore(jdbc), new CouponProperties());
        }

        @Override public CouponResult tokenVerify() { return tokenVerify; }
        @Override public CouponResult sendSms(String phone) { return sendSmsResult; }
        @Override public CouponResult verifySms(String phone, String code) { return verifyResult; }
        @Override public CouponResult termsCheck() { return termsResult; }
    }

    private StubRunner runner;
    private CouponAuthService auth;

    @BeforeEach
    void setUp() {
        runner = new StubRunner(tempDir);
        auth = new CouponAuthService(runner);
    }

    @Test
    void 合法手机号走完整登录流() {
        assertEquals("INVALID_PHONE", auth.startLogin("12345"));
        assertEquals("SMS_SENT", auth.startLogin("13812345678"));
        assertEquals(CouponAuthService.State.SMS_SENT, auth.state());
        assertEquals("138****5678", auth.pendingPhoneMasked());
        assertEquals("AUTHENTICATED", auth.verify("246810"));
        assertEquals(CouponAuthService.State.AUTHENTICATED, auth.state());
    }

    @Test
    void 未进入流程时提交验证码被拒() {
        assertEquals("NOT_IN_FLOW", auth.verify("246810"));
    }

    @Test
    void SMS安全验证分支携带redirectUrl() {
        runner.sendSmsResult = CouponResult.fail("SMS_SECURITY_VERIFY_REQUIRED",
                "need verify at https://security.meituan.com/verify?id=abc");
        assertEquals("VERIFY_REQUIRED", auth.startLogin("13812345678"));
        assertEquals(CouponAuthService.State.VERIFY_REQUIRED, auth.state());
        assertTrue(auth.redirectUrl().startsWith("https://security.meituan.com"));
    }

    @Test
    void check无token时保持未认证() {
        runner.tokenVerify = CouponResult.fail("NO_TOKEN", "");
        assertEquals("NO_TOKEN", auth.check());
        assertEquals(CouponAuthService.State.UNAUTHENTICATED, auth.state());
    }

    @Test
    void checktoken有效时推进为已认证() {
        runner.tokenVerify = CouponResult.ok(true, List.of(), "{}");
        assertEquals("AUTHENTICATED", auth.check());
        assertEquals(CouponAuthService.State.AUTHENTICATED, auth.state());
    }

    @Test
    void 协议未同意单独暴露() {
        runner.termsResult = CouponResult.fail("TERMS_REQUIRED", "");
        assertEquals("TERMS_REQUIRED", auth.checkTerms());
    }

    @Test
    void 手机号脱敏() {
        assertEquals("138****5678", CouponAuthService.mask("13812345678"));
        assertEquals("", CouponAuthService.mask("123"));
        assertEquals("", CouponAuthService.mask(null));
    }
}
