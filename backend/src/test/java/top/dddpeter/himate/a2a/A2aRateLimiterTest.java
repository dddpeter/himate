package top.dddpeter.himate.a2a;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A2A 限流单测（PLAN-A2A-V1 #11）：按 identity 分桶滑动窗口 + 并发 send 闸。
 */
class A2aRateLimiterTest {

    @TempDir
    Path tempDir;

    private A2aPeerStore newStore() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        top.dddpeter.himate.db.DbConfig.initSchema(jdbc);
        return new A2aPeerStore(jdbc);
    }

    @Test
    void 超出额度被拒() {
        A2aAuthenticator auth = new A2aAuthenticator(newStore());
        auth.createPeer("peer-a", 3);
        A2aRateLimiter limiter = new A2aRateLimiter(auth, 60);
        A2aIdentity id = A2aIdentity.peer("peer-a");
        assertTrue(limiter.allow(id));
        assertTrue(limiter.allow(id));
        assertTrue(limiter.allow(id));
        assertFalse(limiter.allow(id), "第 4 次超额度");
    }

    @Test
    void 不同peer互不影响() {
        A2aAuthenticator auth = new A2aAuthenticator(newStore());
        auth.createPeer("peer-a", 1);
        auth.createPeer("peer-b", 1);
        A2aRateLimiter limiter = new A2aRateLimiter(auth, 60);
        assertTrue(limiter.allow(A2aIdentity.peer("peer-a")));
        assertFalse(limiter.allow(A2aIdentity.peer("peer-a")));
        assertTrue(limiter.allow(A2aIdentity.peer("peer-b")), "另一 peer 独立分桶");
    }

    @Test
    void 额度为零等于不限流() {
        A2aAuthenticator auth = new A2aAuthenticator(newStore());
        auth.createPeer("peer-a", 0);
        A2aRateLimiter limiter = new A2aRateLimiter(auth, 60);
        for (int i = 0; i < 100; i++) {
            assertTrue(limiter.allow(A2aIdentity.peer("peer-a")));
        }
    }

    @Test
    void 并发send槽有上限且可释放() {
        A2aAuthenticator auth = new A2aAuthenticator(newStore());
        A2aRateLimiter limiter = new A2aRateLimiter(auth, 60);
        for (int i = 0; i < A2aRateLimiter.MAX_CONCURRENT_SEND; i++) {
            assertTrue(limiter.tryAcquireSendSlot(), "第 " + i + " 个槽应拿到");
        }
        assertFalse(limiter.tryAcquireSendSlot(), "超上限拒绝");
        limiter.releaseSendSlot();
        assertTrue(limiter.tryAcquireSendSlot(), "释放后可再拿");
    }
}
