package top.dddpeter.himate.a2a;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A2A peer 凭证单测（PLAN-A2A-V1 #9）：token 只落 hash、吊销即失效、限流额度可配。
 */
class A2aAuthenticatorTest {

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
    void 创建peer后明文token可认证且库中无明文() {
        A2aPeerStore store = newStore();
        A2aAuthenticator auth = new A2aAuthenticator(store);
        String token = auth.createPeer("peer-a", 60);
        assertNotNull(token);
        assertEquals(64, token.length(), "32 字节 hex");

        A2aIdentity id = auth.authenticate(token);
        assertNotNull(id);
        assertTrue(id.isPeer());
        assertEquals("peer-a", id.name());
        assertEquals("peer-a", id.ownerKey());

        var row = store.findPeer("peer-a");
        assertNotNull(row.get("token_hash"));
        assertFalse(String.valueOf(row.get("token_hash")).contains(token), "库中只有 hash，无明文");
    }

    @Test
    void 错误或空token被拒() {
        A2aAuthenticator auth = new A2aAuthenticator(newStore());
        assertNull(auth.authenticate(null));
        assertNull(auth.authenticate(""));
        assertNull(auth.authenticate("Bearer nope"));
    }

    @Test
    void 吊销后token立即失效() {
        A2aPeerStore store = newStore();
        A2aAuthenticator auth = new A2aAuthenticator(store);
        String token = auth.createPeer("peer-a", 60);
        assertNotNull(auth.authenticate(token));
        store.deletePeer("peer-a");
        assertNull(auth.authenticate(token), "吊销后不可用");
    }

    @Test
    void 禁用后token失效() {
        A2aPeerStore store = newStore();
        A2aAuthenticator auth = new A2aAuthenticator(store);
        String token = auth.createPeer("peer-a", 60);
        store.setEnabled("peer-a", false);
        assertNull(auth.authenticate(token));
    }

    @Test
    void 重名创建被拒() {
        A2aPeerStore store = newStore();
        A2aAuthenticator auth = new A2aAuthenticator(store);
        auth.createPeer("peer-a", 60);
        assertThrows(IllegalStateException.class, () -> auth.createPeer("peer-a", 60));    }

    @Test
    void 限流额度按peer读取() {
        A2aPeerStore store = newStore();
        A2aAuthenticator auth = new A2aAuthenticator(store);
        auth.createPeer("peer-a", 7);
        assertEquals(7, auth.rateLimitOf(A2aIdentity.peer("peer-a")));
        assertEquals(60, auth.rateLimitOf(A2aIdentity.USER));
    }

    @Test
    void 出站对端CRUD() {
        A2aPeerStore store = newStore();
        store.upsertOutbound("agent-x", "https://example.com/a2a", "tok", "tenant1", "chat");
        assertNotNull(store.findOutbound("agent-x"));
        assertEquals(1, store.listEnabledOutbound().size());
        store.upsertOutbound("agent-x", "https://example.com/b", "tok2", null, null);
        assertEquals("https://example.com/b", store.findOutbound("agent-x").get("url"));
        store.setOutboundEnabled("agent-x", false);
        assertEquals(0, store.listEnabledOutbound().size());
        assertEquals(1, store.deleteOutbound("agent-x"));
    }
}
