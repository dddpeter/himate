package top.dddpeter.himate.controller;

import static org.mockito.Mockito.mock;
import top.dddpeter.himate.tools.StoragePathService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.MediaProviderStore;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.media.MediaEnvMigrator;
import top.dddpeter.himate.media.MediaProviderRegistry;
import top.dddpeter.himate.media.MediaSettings;
import top.dddpeter.himate.media.MediaStorageService;
import top.dddpeter.himate.tools.FileStorageService;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * MediaController 单测（PLAN-MEDIA-UI R1）：打码回显、api-key「空/打码保留原值」、
 * 校验错误、设置读写、在线测试端点对禁用/无 Key 实例的配置错误透传。
 */
class MediaControllerTest {

    @TempDir
    Path tempDir;

    private JdbcTemplate newJdbc() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("t.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return jdbc;
    }

    /** 完整装配（真实工厂链），返回 controller + store。 */
    private record Ctx(MediaController controller, MediaProviderStore store, MediaSettings settings) {}

    private Ctx ctx() {
        JdbcTemplate jdbc = newJdbc();
        SessionMetaStore meta = new SessionMetaStore(jdbc);
        MediaProviderStore store = new MediaProviderStore(jdbc);
        MediaSettings settings = new MediaSettings(meta, "", true);
        var factory = new top.dddpeter.himate.media.provider.SenseNovaImageProviderFactory(
                new FileStorageService(new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), tempDir.resolve("files").toString())));
        MediaStorageService storage = new MediaStorageService(new FileStorageService(new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), tempDir.resolve("files").toString())));
        MediaProviderRegistry registry = new MediaProviderRegistry(store, List.of(factory), List.of(),
                settings, storage, new MediaEnvMigrator(store, meta, new top.dddpeter.himate.config.MediaProperties(), k -> null));
        return new Ctx(new MediaController(store, registry, settings), store, settings);
    }

    @Test
    void 打码回显与新建实例() {
        Ctx c = ctx();
        Map<String, Object> body = new HashMap<>();
        body.put("id", "sn-1");
        body.put("type", "sensenova");
        body.put("name", "主账号");
        body.put("apiKey", "sk-abcdef123456");
        body.put("model", "sensenova-u1-fast");
        var out = c.controller().createProvider(body);

        @SuppressWarnings("unchecked")
        Map<String, Object> provider = (Map<String, Object>) out.get("provider");
        assertEquals("****3456", provider.get("apiKey"), "回显必须打码");
        assertEquals("sk-abcdef123456", c.store().find("sn-1").orElseThrow().apiKey(), "库内明文");

        // id 冲突
        assertThrows(IllegalArgumentException.class, () -> c.controller().createProvider(body));
        // 非法 type
        Map<String, Object> badType = new HashMap<>(body);
        badType.put("id", "x");
        badType.put("type", "nope");
        assertThrows(IllegalArgumentException.class, () -> c.controller().createProvider(badType));
        // 非法 id
        Map<String, Object> badId = new HashMap<>(body);
        badId.put("id", "-bad id!");
        assertThrows(IllegalArgumentException.class, () -> c.controller().createProvider(badId));
    }

    @Test
    void 更新时空值与打码保留原Key() {
        Ctx c = ctx();
        Map<String, Object> create = new HashMap<>();
        create.put("id", "sn-1");
        create.put("type", "sensenova");
        create.put("apiKey", "sk-original-key");
        c.controller().createProvider(create);

        // 空值 = 保留
        Map<String, Object> keep = new HashMap<>();
        keep.put("apiKey", "");
        keep.put("name", "改名");
        c.controller().updateProvider("sn-1", keep);
        assertEquals("sk-original-key", c.store().find("sn-1").orElseThrow().apiKey());
        assertEquals("改名", c.store().find("sn-1").orElseThrow().name());

        // 打码值 = 保留
        Map<String, Object> masked = new HashMap<>();
        masked.put("apiKey", "****-key");
        c.controller().updateProvider("sn-1", masked);
        assertEquals("sk-original-key", c.store().find("sn-1").orElseThrow().apiKey());

        // 新 Key = 替换
        Map<String, Object> replace = new HashMap<>();
        replace.put("apiKey", "sk-new-key-9");
        c.controller().updateProvider("sn-1", replace);
        assertEquals("sk-new-key-9", c.store().find("sn-1").orElseThrow().apiKey());

        // 打码回显
        var list = c.controller().listProviders();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) list.get("providers");
        assertEquals("****ey-9", items.get(0).get("apiKey"));
    }

    @Test
    void 启停与删除() {
        Ctx c = ctx();
        Map<String, Object> create = new HashMap<>();
        create.put("id", "sn-1");
        create.put("type", "sensenova");
        create.put("apiKey", "sk-x");
        c.controller().createProvider(create);

        c.controller().setEnabled("sn-1", Map.of("enabled", false));
        assertFalse(c.store().find("sn-1").orElseThrow().enabled());

        c.controller().setEnabled("sn-1", Map.of("enabled", true));
        assertTrue(c.store().find("sn-1").orElseThrow().enabled());

        // 删除不存在：removed=false 不抛
        assertEquals(false, c.controller().deleteProvider("ghost").get("removed"));

        // 默认指向被删实例：自动清空回退按优先级
        c.settings().saveImageDefaultProvider("sn-1");
        c.controller().deleteProvider("sn-1");
        assertEquals("", c.settings().imageDefaultProvider());
    }

    @Test
    void 设置读写往返() {
        Ctx c = ctx();
        var out = c.controller().putSettings(Map.of("imageDefaultProvider", "sn-1", "downloadToLocal", false));
        assertEquals("sn-1", out.get("imageDefaultProvider"));
        assertEquals(false, out.get("downloadToLocal"));
        assertEquals("db", out.get("imageDefaultProviderSource"));

        // 清空回退
        var cleared = c.controller().putSettings(Map.of("imageDefaultProvider", ""));
        assertEquals("", cleared.get("imageDefaultProvider"));
    }

    @Test
    void 测试端点配置错误透传() {
        Ctx c = ctx();
        Map<String, Object> create = new HashMap<>();
        create.put("id", "sn-nokey");
        create.put("type", "sensenova");
        create.put("apiKey", "");
        c.controller().createProvider(create);

        // 无 Key：直接报配置错误，不发真实请求
        var out = c.controller().testProvider("sn-nokey");
        assertEquals(false, out.get("success"));
        assertEquals("未配置 api-key", out.get("error"));

        // 禁用
        Map<String, Object> create2 = new HashMap<>();
        create2.put("id", "sn-off");
        create2.put("type", "sensenova");
        create2.put("apiKey", "sk-y");
        create2.put("enabled", false);
        c.controller().createProvider(create2);
        var out2 = c.controller().testProvider("sn-off");
        assertEquals("实例已禁用", out2.get("error"));

        // 不存在
        assertThrows(IllegalArgumentException.class, () -> c.controller().testProvider("ghost"));
    }
}
