package top.dddpeter.himate.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.server.AbstractConfigurableWebServerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.SessionMetaStore;

import java.net.InetAddress;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * NetworkSettings 单测：模式持久化与派生（db 优先 / env 兜底）、容器绑定地址套用
 * （db 有值才覆盖，未设置时保留 yml/env 行为）、localOnly 动态派生、非法值拒绝。
 */
class NetworkSettingsTest {

    @TempDir
    Path tempDir;

    private SessionMetaStore metaStore() throws Exception {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("test.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new SessionMetaStore(jdbc);
    }

    /** 可断言绑定地址的工厂桩。 */
    private static AbstractConfigurableWebServerFactory factory() {
        return new AbstractConfigurableWebServerFactory() {};
    }

    // ==================== 模式派生 ====================

    @Test
    void 未设置时按env默认派生() throws Exception {
        NetworkSettings s = new NetworkSettings(metaStore(), true);
        assertEquals(NetworkSettings.MODE_LOCAL, s.desiredMode());
        assertEquals(NetworkSettings.MODE_LOCAL, s.activeMode());
        assertTrue(s.localOnly());
        assertFalse(s.restartRequired());
    }

    @Test
    void envLocalOnlyFalse时默认局域网() throws Exception {
        // 对位 SERVER_ADDRESS=0.0.0.0 显式 env 部署：未设置 db 时 desired=lan、active=lan
        NetworkSettings s = new NetworkSettings(metaStore(), false);
        assertEquals(NetworkSettings.MODE_LAN, s.desiredMode());
        assertEquals(NetworkSettings.MODE_LAN, s.activeMode());
        assertFalse(s.localOnly());
    }

    @Test
    void db值优先于env() throws Exception {
        SessionMetaStore store = metaStore();
        store.putConfig(NetworkSettings.CONFIG_KEY, "lan");
        NetworkSettings s = new NetworkSettings(store, true);
        assertEquals(NetworkSettings.MODE_LAN, s.desiredMode());
        assertEquals(NetworkSettings.MODE_LAN, s.activeMode());
        assertFalse(s.localOnly());
    }

    @Test
    void db脏值按未设置处理() throws Exception {
        SessionMetaStore store = metaStore();
        store.putConfig(NetworkSettings.CONFIG_KEY, "everywhere");
        NetworkSettings s = new NetworkSettings(store, true);
        assertEquals(NetworkSettings.MODE_LOCAL, s.desiredMode());
        assertNull(s.dbMode());
    }

    // ==================== 保存 ====================

    @Test
    void 保存落库并即时影响回环过滤() throws Exception {
        SessionMetaStore store = metaStore();
        NetworkSettings s = new NetworkSettings(store, true);
        assertTrue(s.localOnly());
        s.save(" LAN ");
        assertEquals(NetworkSettings.MODE_LAN, s.desiredMode());
        assertFalse(s.localOnly(), "保存后回环过滤应立即跟随（安全方向即时）");
        assertEquals(NetworkSettings.MODE_LAN, store.getConfig(NetworkSettings.CONFIG_KEY));
        assertTrue(s.restartRequired(), "active 仍是启动时的 local，绑定变更需重启");
    }

    @Test
    void 保存后与active不一致要求重启() throws Exception {
        SessionMetaStore store = metaStore();
        NetworkSettings s = new NetworkSettings(store, true);
        // 构造 active=lan：db 先存 lan 再构建（模拟上一进程以 lan 启动）
        store.putConfig(NetworkSettings.CONFIG_KEY, "lan");
        NetworkSettings runningLan = new NetworkSettings(store, true);
        assertEquals(NetworkSettings.MODE_LAN, runningLan.activeMode());
        assertFalse(runningLan.restartRequired());
        // 运行中切回 local：active 仍 lan，需重启收回绑定
        runningLan.save("local");
        assertEquals(NetworkSettings.MODE_LOCAL, runningLan.desiredMode());
        assertEquals(NetworkSettings.MODE_LAN, runningLan.activeMode());
        assertTrue(runningLan.restartRequired());
    }

    @Test
    void 非法模式被拒绝() throws Exception {
        NetworkSettings s = new NetworkSettings(metaStore(), true);
        assertThrows(IllegalArgumentException.class, () -> s.save("0.0.0.0"));
        assertThrows(IllegalArgumentException.class, () -> s.save(null));
    }

    @Test
    void normalize规范化() {
        assertEquals(NetworkSettings.MODE_LAN, NetworkSettings.normalize(" LAN "));
        assertEquals(NetworkSettings.MODE_LOCAL, NetworkSettings.normalize("Local"));
        assertNull(NetworkSettings.normalize("loopback"));
        assertNull(NetworkSettings.normalize(""));
        assertNull(NetworkSettings.normalize(null));
    }

    // ==================== 容器绑定 ====================

    @Test
    void db设置lan时覆盖绑定地址() throws Exception {
        SessionMetaStore store = metaStore();
        store.putConfig(NetworkSettings.CONFIG_KEY, "lan");
        NetworkSettings s = new NetworkSettings(store, true);
        AbstractConfigurableWebServerFactory f = factory();
        s.customize(f);
        assertEquals(InetAddress.getByName("0.0.0.0"), f.getAddress());
    }

    @Test
    void db设置local时绑定回环() throws Exception {
        NetworkSettings s = new NetworkSettings(metaStore(), true);
        s.save("local");
        AbstractConfigurableWebServerFactory f = factory();
        s.customize(f);
        assertEquals(InetAddress.getByName("127.0.0.1"), f.getAddress());
    }

    @Test
    void 未设置时不碰容器地址() throws Exception {
        NetworkSettings s = new NetworkSettings(metaStore(), false);
        AbstractConfigurableWebServerFactory f = factory();
        s.customize(f);
        assertNull(f.getAddress(), "未设置 db 时应保留 yml/env 的 server.address 行为");
    }

    @Test
    void addressText映射() {
        assertEquals("127.0.0.1", NetworkSettings.addressText(NetworkSettings.MODE_LOCAL));
        assertEquals("0.0.0.0", NetworkSettings.addressText(NetworkSettings.MODE_LAN));
    }
}
