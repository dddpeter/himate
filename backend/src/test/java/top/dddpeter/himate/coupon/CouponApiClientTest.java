package top.dddpeter.himate.coupon;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.SessionMetaStore;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CouponApiClient 单测：本地 HttpServer 模拟美团端点，验证请求契约（body/query）
 * 与响应映射（错误码表 / format_coupon / redirectUrl / token 脱敏）。无子进程、无外呼。
 */
class CouponApiClientTest {

    @TempDir
    Path tempDir;

    static HttpServer server;
    static final AtomicReference<String> lastPath = new AtomicReference<>("");
    static final AtomicReference<String> lastQuery = new AtomicReference<>("");
    static final AtomicReference<String> lastBody = new AtomicReference<>("");
    static volatile String responseBody = "{}";

    @BeforeAll
    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            lastPath.set(exchange.getRequestURI().getPath());
            lastQuery.set(exchange.getRequestURI().getRawQuery() == null ? "" : exchange.getRequestURI().getRawQuery());
            byte[] body = exchange.getRequestBody().readAllBytes();
            lastBody.set(new String(body, StandardCharsets.UTF_8));
            byte[] resp = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();
    }

    @AfterAll
    static void stopServer() {
        server.stop(0);
    }

    /** 指向本地 mock 的客户端（每用例独立 SQLite，避免 app_config 串测试）。 */
    private CouponApiClient newClient() {
        var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("cfg-" + System.nanoTime() + ".db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        CouponProperties props = new CouponProperties();
        props.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        props.setSubChannelCode("ch-test");
        props.setLch("lchtest");
        return new CouponApiClient(new CouponSettings(new SessionMetaStore(jdbc), props));
    }

    @Test
    void 发券成功_券明细按format_coupon映射() {
        responseBody = """
                {"code": 0, "data": {"successEquityList": [
                    {"userEquityName": "外卖红包", "discountAmountYuanStr": "8", "priceLimitType": 2,
                     "priceLimitAmountYuanStr": "30", "beginTime": 1764787200000, "endTime": 1765392000000,
                     "jumpUrl": "https://x.meituan.com/use"}
                ]}}
                """;
        CouponResult r = newClient().issue("ch-test", "ut-token", "redeem123", true);
        assertTrue(r.success());
        assertTrue(r.isFirstIssue());
        assertEquals(1, r.coupons().size());
        CouponResult.CouponView c = r.coupons().get(0);
        assertEquals("外卖红包", c.name());
        assertEquals("8", c.amount());
        assertEquals("满30元可用", c.useCondition());
        assertTrue(c.validEnd().matches("\\d{4}-\\d{2}-\\d{2}"), "毫秒时间戳应转 UTC+8 日期: " + c.validEnd());
        assertTrue(c.jumpUrl().contains("lch=lchtest"), "跳转链接应拼 lch: " + c.jumpUrl());
        assertFalse(r.raw().contains("ut-token"), "raw 应脱敏 token");
        // 请求契约：body 携带 subChannelCode/token/equityPkgRedeemCode
        assertEquals("/eds/standard/equity/pkg/issue/claw", lastPath.get());
        assertTrue(lastBody.get().contains("\"subChannelCode\":\"ch-test\""));
        assertTrue(lastBody.get().contains("\"equityPkgRedeemCode\":\"redeem123\""));
    }

    @Test
    void 发券业务错误码映射() {
        responseBody = "{\"code\": 4010, \"message\": \"你今天已经通过小美领取过美团权益了，明天再来哦～\"}";
        CouponResult r = newClient().issue("ch", "ut-token", "rc", false);
        assertFalse(r.success());
        assertTrue(r.isAlreadyReceived());
        assertTrue(r.message().contains("明天再来"));

        responseBody = "{\"code\": 4009, \"message\": \"活动已结束\"}";
        r = newClient().issue("ch", "ut-token", "rc", false);
        assertEquals("ACTIVITY_ENDED", r.errorCode());

        responseBody = "{\"code\": 4011, \"message\": \"已发完\"}";
        r = newClient().issue("ch", "ut-token", "rc", false);
        assertEquals("QUOTA_EXHAUSTED", r.errorCode());
    }

    @Test
    void 发送验证码_安全验证限流携带redirectUrl() {
        responseBody = """
                {"code": 20010, "data": {"redirectUrl": "https://security.meituan.com/verify?id=1"},
                 "message": "需要完成安全验证"}
                """;
        CouponResult r = newClient().sendSms("13812345678", "device-uuid");
        assertFalse(r.success());
        assertEquals("SMS_SECURITY_VERIFY_REQUIRED", r.errorCode());
        assertEquals("https://security.meituan.com/verify?id=1", r.redirectUrl());
        assertTrue(lastBody.get().contains("\"mobile\":\"13812345678\""));
        assertTrue(lastBody.get().contains("\"uuid\":\"device-uuid\""));
        // 响应里的手机号脱敏
        assertFalse(r.raw().contains("13812345678"), "raw 不得包含完整手机号");
    }

    @Test
    void 发送验证码_频控日限错误映射() {
        responseBody = "{\"code\": 20006, \"message\": \"该手机号今日发送短信次数已达上限\"}";
        CouponResult r = newClient().sendSms("13812345678", "uuid");
        assertEquals("SMS_MOBILE_DAILY_LIMIT", r.errorCode());
    }

    @Test
    void 提交验证码成功_返回user_token且脱敏() {
        responseBody = "{\"code\": 0, \"data\": {\"token\": \"new-ut-token-abc\"}}";
        CouponResult r = newClient().verifySms("13812345678", "246810", "uuid");
        assertTrue(r.success());
        assertEquals("new-ut-token-abc", r.userToken());
        assertFalse(r.raw().contains("new-ut-token-abc"), "响应中的 token 应脱敏");
    }

    @Test
    void token校验_走query参数且失效码映射() {
        responseBody = "{\"code\": 0}";
        CouponResult r = newClient().tokenVerify("ut-check-token");
        assertTrue(r.success());
        assertEquals("ut-check-token", r.userToken());
        assertEquals("token=ut-check-token", lastQuery.get(), "token 必须走 query 参数（auth.py 契约）");

        responseBody = "{\"code\": 20005, \"message\": \"用户未登录或 Token 已过期\"}";
        r = newClient().tokenVerify("ut-check-token");
        assertFalse(r.success());
        assertEquals("TOKEN_INVALID", r.errorCode());
    }

    @Test
    void 查询成功_多条记录券明细展平() {
        responseBody = """
                {"code": 0, "data": [
                    {"equityRedeemCode": "rc1", "successEquityList": [
                        {"userEquityName": "券A", "discountAmountYuanStr": "3", "priceLimitType": 1}]},
                    {"equityRedeemCode": "rc2", "successEquityList": [
                        {"userEquityName": "券B", "discountAmountYuanStr": "5", "priceLimitType": 1}]}
                ]}
                """;
        CouponResult r = newClient().query("ch-test", "ut-token", List.of("rc1", "rc2"));
        assertTrue(r.success());
        assertEquals(2, r.coupons().size());
        assertEquals("券A", r.coupons().get(0).name());
        assertTrue(lastBody.get().contains("\"equityPkgRedeemCodeList\":[\"rc1\",\"rc2\"]"));
    }

    @Test
    void 网络故障返回网络错误而非认证错误() {
        CouponApiClient badClient;
        {
            var ds = new org.springframework.jdbc.datasource.SimpleDriverDataSource(new org.sqlite.JDBC(),
                    "jdbc:sqlite:" + tempDir.resolve("cfg-bad.db").toAbsolutePath());
            var jdbc = new JdbcTemplate(ds);
            DbConfig.initSchema(jdbc);
            CouponProperties props = new CouponProperties();
            props.setBaseUrl("http://127.0.0.1:1"); // 不可达端口
            props.setSubChannelCode("ch");
            badClient = new CouponApiClient(new CouponSettings(new SessionMetaStore(jdbc), props));
        }
        CouponResult r = badClient.tokenVerify("ut");
        assertFalse(r.success());
        assertFalse(r.isTokenInvalid() || r.isNoToken(), "网络故障不得误判为认证失效");
    }
}
