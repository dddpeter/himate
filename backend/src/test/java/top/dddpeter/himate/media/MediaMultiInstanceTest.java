package top.dddpeter.himate.media;

import static org.mockito.Mockito.mock;
import top.dddpeter.himate.tools.StoragePathService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.config.MediaProperties;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.MediaProviderStore;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.media.provider.SenseNovaImageProvider;
import top.dddpeter.himate.tools.FileStorageService;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PLAN-MEDIA-UI R1 核心单测：迁移幂等、Registry reload 并发与路由、实体 params 序列化。
 * （打码与「空值保留原值」在 MediaControllerTest，在线测试端点错误透传同上。）
 */
class MediaMultiInstanceTest {

    @TempDir
    Path tempDir;

    private JdbcTemplate newJdbc() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("t.db").toAbsolutePath());
        var jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return jdbc;
    }

    private SessionMetaStore newMeta(JdbcTemplate jdbc) {
        return new SessionMetaStore(jdbc);
    }

    // ==================== 迁移幂等 ====================

    @Test
    void 首次迁移入库并置标记_二次启动跳过() {
        JdbcTemplate jdbc = newJdbc();
        SessionMetaStore meta = newMeta(jdbc);
        MediaProviderStore store = new MediaProviderStore(jdbc);
        MediaProperties props = new MediaProperties();
        MediaProperties.Provider cfg = new MediaProperties.Provider();
        cfg.setApiKey("sk-migrate");
        cfg.setEndpoint("https://token.sensenova.cn/v1/images/generations");
        cfg.setModel("sensenova-u1-fast");
        cfg.getParams().put("size", "2720x1536");
        props.getProviders().put("sensenova", cfg);

        MediaEnvMigrator first = new MediaEnvMigrator(store, meta, props, k -> null);
        assertEquals(1, store.list().size());
        MediaProviderEntity migrated = store.list().get(0);
        assertEquals("sensenova", migrated.id());
        assertEquals("sk-migrate", migrated.apiKey());
        assertEquals("2720x1536", migrated.param("size", ""));
        assertTrue("true".equals(meta.getConfig(MediaEnvMigrator.MIGRATED_FLAG_KEY)));

        // 改 yml 配置：二次构造必须跳过（DB 是唯一事实源）
        cfg.setApiKey("sk-changed-after-migration");
        MediaEnvMigrator second = new MediaEnvMigrator(store, meta, props, k -> null);
        assertEquals(1, store.list().size());
        assertEquals("sk-migrate", store.list().get(0).apiKey(), "标记已置后 env/yml 不再生效");
    }

    @Test
    void 无凭证时仅置标记() {
        JdbcTemplate jdbc = newJdbc();
        SessionMetaStore meta = newMeta(jdbc);
        MediaProviderStore store = new MediaProviderStore(jdbc);
        new MediaEnvMigrator(store, meta, new MediaProperties(), k -> null);
        assertEquals(0, store.list().size());
        assertTrue("true".equals(meta.getConfig(MediaEnvMigrator.MIGRATED_FLAG_KEY)));
    }

    // ==================== Registry reload ====================

    /** 可控假工厂：按实体直接返回 stub provider。 */
    private static final class StubProvider implements MediaProvider {
        private final MediaProviderEntity e;
        private final MediaCapability cap;

        StubProvider(MediaProviderEntity e, MediaCapability cap) {
            this.e = e;
            this.cap = cap;
        }

        @Override
        public String name() { return e.id(); }

        @Override
        public String type() { return e.type(); }

        @Override
        public int priority() { return e.priority(); }

        @Override
        public java.util.Set<MediaCapability> capabilities() {
            return e.enabled() ? java.util.Set.of(cap) : java.util.Set.of();
        }

        @Override
        public MediaResult generate(MediaRequest request) {
            return MediaResult.ok("https://stub/" + e.id(), "image", e.id());
        }
    }

    private static final class StubFactory implements MediaProviderFactory {
        private final MediaCapability cap;

        StubFactory(MediaCapability cap) {
            this.cap = cap;
        }

        @Override
        public String type() { return "stub"; }

        @Override
        public MediaProvider create(MediaProviderEntity entity) {
            return new StubProvider(entity, cap);
        }
    }

    @Test
    void reload按表重建索引_启停即时生效() {
        JdbcTemplate jdbc = newJdbc();
        SessionMetaStore meta = newMeta(jdbc);
        MediaProviderStore store = new MediaProviderStore(jdbc);
        MediaSettings settings = new MediaSettings(meta, "", true);
        MediaStorageService storage = new MediaStorageService(
                new FileStorageService(new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), tempDir.resolve("files").toString())));
        MediaProviderRegistry registry = new MediaProviderRegistry(store,
                List.of(new StubFactory(MediaCapability.IMAGE)), List.of(), settings, storage,
                new MediaEnvMigrator(store, meta, new MediaProperties(), k -> null));

        // 空表：无 provider
        assertEquals(0, registry.providers().size());

        // 入两个实例（a 优先级低）→ reload 后都注册
        long now = System.currentTimeMillis();
        store.upsert(new MediaProviderEntity("a", "stub", "A", true, 200, "", "k", "", Map.of(), now, now));
        store.upsert(new MediaProviderEntity("b", "stub", "B", true, 10, "", "k", "", Map.of(), now, now));
        registry.reload();
        assertEquals(2, registry.providers().size());

        // 路由：无 default → priority 首个 = b
        MediaResult r = registry.generate(new MediaRequest("x", MediaCapability.IMAGE, Map.of()));
        assertEquals("b", r.providerName());

        // 设 default → 命中 a（MediaSettings 即时生效，无需 reload）
        settings.saveImageDefaultProvider("a");
        assertEquals("a", registry.generate(new MediaRequest("x", MediaCapability.IMAGE, Map.of())).providerName());

        // 禁用 b → reload 后只剩 a；default 指向 a 仍生效
        store.upsert(new MediaProviderEntity("b", "stub", "B", false, 10, "", "k", "", Map.of(), now, now));
        registry.reload();
        assertEquals(1, registry.providers().size());
        assertEquals("a", registry.generate(new MediaRequest("x", MediaCapability.IMAGE, Map.of())).providerName());

        // 删除全部 → 回退失败结果（不抛异常）
        store.delete("a");
        store.delete("b");
        settings.saveImageDefaultProvider("");
        registry.reload();
        MediaResult err = registry.generate(new MediaRequest("x", MediaCapability.IMAGE, Map.of()));
        assertFalse(err.success());
    }

    @Test
    void reload并发调用不损坏索引() throws Exception {
        JdbcTemplate jdbc = newJdbc();
        SessionMetaStore meta = newMeta(jdbc);
        MediaProviderStore store = new MediaProviderStore(jdbc);
        MediaSettings settings = new MediaSettings(meta, "", true);
        MediaStorageService storage = new MediaStorageService(
                new FileStorageService(new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), tempDir.resolve("files").toString())));
        MediaProviderRegistry registry = new MediaProviderRegistry(store,
                List.of(new StubFactory(MediaCapability.IMAGE)), List.of(), settings, storage,
                new MediaEnvMigrator(store, meta, new MediaProperties(), k -> null));
        store.upsert(new MediaProviderEntity("a", "stub", "A", true, 10, "", "k", "", Map.of(),
                System.currentTimeMillis(), System.currentTimeMillis()));

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    for (int j = 0; j < 50; j++) {
                        registry.reload();
                        registry.generate(new MediaRequest("x", MediaCapability.IMAGE, Map.of()));
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(60, TimeUnit.SECONDS), "并发 reload 未在超时内完成");
        pool.shutdownNow();
        assertEquals(1, registry.providers().size(), "并发 reload 后索引仍完整");
        assertEquals(null, failure.get(), () -> String.valueOf(failure.get()));
    }

    // ==================== 实体 params 序列化 ====================

    @Test
    void paramsJson往返() {
        MediaProviderEntity e = new MediaProviderEntity("x", "sensenova", "X", true, 10, "", "", "",
                Map.of("size", "2048x2048", "watermark", "false"), 0L, 0L);
        Map<String, String> round = MediaProviderEntity.parseParams(e.paramsJson());
        assertEquals("2048x2048", round.get("size"));
        assertEquals("false", round.get("watermark"));
        // 坏 JSON 降级空 Map，不抛异常
        assertTrue(MediaProviderEntity.parseParams("{bad").isEmpty());
        assertTrue(MediaProviderEntity.parseParams(null).isEmpty());
    }

    // ==================== 在线测试（真实 HTTP stub）====================

    @Test
    void 在线测试走真实生成链路() throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress(0), 0);
        int port = server.getAddress().getPort();
        byte[] ok = "{\"data\":[{\"url\":\"https://cdn.example.com/t.png\"}]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        server.createContext("/", ex -> {
            ex.sendResponseHeaders(200, ok.length);
            try (var os = ex.getResponseBody()) {
                os.write(ok);
            }
        });
        server.start();
        try {
            JdbcTemplate jdbc = newJdbc();
            SessionMetaStore meta = newMeta(jdbc);
            MediaProviderStore store = new MediaProviderStore(jdbc);
            store.upsert(new MediaProviderEntity("s1", "sensenova", "S1", true, 10,
                    "http://localhost:" + port + "/v1/images", "k1", "m", Map.of(),
                    System.currentTimeMillis(), System.currentTimeMillis()));
            var factory = new top.dddpeter.himate.media.provider.SenseNovaImageProviderFactory(
                    new FileStorageService(new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), tempDir.resolve("files").toString())));
            MediaProvider provider = factory.create(store.find("s1").orElseThrow());

            MediaResult r = provider.generate(new MediaRequest("测试", MediaCapability.IMAGE, Map.of()));
            assertTrue(r.success(), () -> r.errorMessage());
            assertEquals("s1", r.providerName());
            assertTrue(new SenseNovaImageProvider(store.find("s1").orElseThrow(), null).configured());
        } finally {
            server.stop(0);
        }
    }
}
