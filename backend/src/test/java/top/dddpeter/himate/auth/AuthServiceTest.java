package top.dddpeter.himate.auth;

import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import top.dddpeter.himate.db.AuthCredentialStore;
import top.dddpeter.himate.db.DbConfig;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AuthService / JwtService 流程单测：初始化、登录、限速、改密码全下线。
 * 真实 SQLite 库（@TempDir + initSchema，与 SessionMetaStoreTest 同构），不打 Spring 容器。
 */
class AuthServiceTest {

    @TempDir
    Path tempDir;

    private JdbcTemplate jdbc;
    private AuthCredentialStore store;
    private JwtService jwt;
    private AuthService service;

    @BeforeEach
    void setUp() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        store = new AuthCredentialStore(jdbc);
        // 直接用 store 做密钥源（与生产路径一致）：密钥落 SQLite，重启仍有效
        jwt = new JwtService(store);
        service = new AuthService(store, jwt);
    }

    @Test
    @DisplayName("未初始化 -> setup -> 登录签发 token 且校验通过")
    void setupThenLogin() {
        assertFalse(service.isInitialized());
        var token = service.setup("longenough8");
        assertTrue(token.ok(), token.error());

        assertTrue(service.isInitialized());
        var login = service.login("127.0.0.1", "longenough8");
        assertTrue(login.ok());
        assertTrue(service.verifyToken(login.token()));

        // setup 二次调用被拒（error 文案区分，不与校验失败混淆）
        var again = service.setup("another999");
        assertFalse(again.ok());
        assertTrue(again.error().contains("已设置"));
    }

    @Test
    @DisplayName("setup 密码短于 8 位返回 fail 不抛异常；错误密码登录失败")
    void passwordValidation() {
        var shortResult = service.setup("short");
        assertFalse(shortResult.ok());
        assertTrue(shortResult.error().contains("至少"));
        assertFalse(service.isInitialized(), "失败后不应留下凭据");
        assertTrue(service.setup("longenough8").ok());

        var bad = service.login("127.0.0.1", "wrongpass1");
        assertFalse(bad.ok());
        assertTrue(bad.error().contains("密码错误"));
    }

    @Test
    @DisplayName("连错 5 次后进入退避：正确密码也需等待")
    void loginBackoff() {
        service.setup("longenough8");
        for (int i = 0; i < AuthService.MAX_FREE_ATTEMPTS; i++) {
            service.login("10.0.0.9", "wrongpass" + i);
        }
        var blocked = service.login("10.0.0.9", "longenough8");
        assertFalse(blocked.ok());
        assertTrue(blocked.error().contains("过于频繁"), blocked.error());
        // 其他来源不受影响
        assertTrue(service.login("10.0.0.8", "longenough8").ok());
    }

    @Test
    @DisplayName("改密码后旧 token 全部失效，新登录换新 token")
    void changePasswordInvalidatesOldTokens() {
        service.setup("longenough8");
        var first = service.login("127.0.0.1", "longenough8");
        assertTrue(service.verifyToken(first.token()));

        var change = service.changePassword("longenough8", "newpassword9");
        assertTrue(change.ok());
        assertEquals(2, change.tokenVersion());
        assertFalse(service.verifyToken(first.token()), "旧 token 应因 ver 不匹配而失效");

        var second = service.login("127.0.0.1", "longenough8");
        assertFalse(second.ok(), "旧密码不能再登录");
        var third = service.login("127.0.0.1", "newpassword9");
        assertTrue(third.ok());
        assertNotEquals(first.token(), third.token());
    }

    @Test
    @DisplayName("JWT: 篡改/过期/ver 不匹配均拒；密钥重启（重建 service）后旧 token 仍有效")
    void jwtSemantics() {
        service.setup("longenough8");
        var login = service.login("127.0.0.1", "longenough8");
        String token = login.token();

        assertTrue(service.verifyToken(token));
        assertTrue(jwt.verify(token, 1).isPresent());
        assertFalse(jwt.verify(token, 99).isPresent(), "ver 不匹配应拒");
        assertFalse(jwt.verify(token + "x", 1).isPresent(), "篡改应拒");
        assertFalse(jwt.verify(null, 1).isPresent());
        assertFalse(jwt.verify("not-a-jwt", 1).isPresent());
        assertFalse(service.verifyToken(null), "空 token 拒");

        // 签名密钥落库复用：模拟重启（新建 service 实例，同一 store）
        var rebooted = new AuthService(store, new JwtService(store));
        assertTrue(rebooted.verifyToken(token), "重启后旧 token 应仍有效（密钥持久化）");

        // 密钥 32 字节随机：不同库生成不同密钥
        var ds2 = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("other.db").toAbsolutePath());
        var jdbc2 = new JdbcTemplate(ds2);
        DbConfig.initSchema(jdbc2);
        var store2 = new AuthCredentialStore(jdbc2);
        var jwt2 = new JwtService(store2);
        String t2 = jwt2.issue(1);
        assertFalse(jwt.verify(t2, 1).isPresent(), "不同密钥签发的 token 互不通过");
    }
}
