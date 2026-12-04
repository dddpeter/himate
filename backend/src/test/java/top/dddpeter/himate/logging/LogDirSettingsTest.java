package top.dddpeter.himate.logging;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.mock.env.MockEnvironment;
import top.dddpeter.himate.db.DbConfig;
import top.dddpeter.himate.db.SessionMetaStore;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LogDirSettings 单测：默认值来源、落库优先、~ 展开、目录可用性校验与回滚语义。
 */
class LogDirSettingsTest {

    @TempDir
    Path tempDir;

    private SessionMetaStore store() throws Exception {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tempDir.resolve("db.sqlite"));
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new SessionMetaStore(jdbc);
    }

    private LogDirSettings settings(String envDir) throws Exception {
        MockEnvironment env = new MockEnvironment();
        if (envDir != null) {
            env.setProperty(LogPaths.PROPERTY, envDir);
        }
        return new LogDirSettings(store(), env);
    }

    @Test
    void 无配置时回落默认目录() throws Exception {
        LogDirSettings s = settings(null);
        assertEquals(LogPaths.defaultDir().toAbsolutePath().normalize(), s.current());
        assertEquals("env", s.source());
    }

    @Test
    void env配置生效并展开波浪号() throws Exception {
        LogDirSettings s = settings("~/himate-test-logs");
        Path home = Path.of(System.getProperty("user.home"));
        assertEquals(home.resolve("himate-test-logs").toAbsolutePath().normalize(), s.current());
    }

    @Test
    void 保存后落库且重启优先取库内值() throws Exception {
        Path target = tempDir.resolve("logs-a");
        LogDirSettings s = settings(null);
        Path saved = s.save(target.toString());
        assertEquals(target.toAbsolutePath().normalize(), saved);
        assertEquals("db", s.source());

        // 同一库重新构造：库内值优先于 env
        LogDirSettings reopened = new LogDirSettings(store(),
                new MockEnvironment().withProperty(LogPaths.PROPERTY, tempDir.resolve("another").toString()));
        assertEquals(saved, reopened.current());
        assertEquals("db", reopened.source());
    }

    @Test
    void 目录会被自动创建() throws Exception {
        Path target = tempDir.resolve("nested").resolve("deep").resolve("logs");
        LogDirSettings s = settings(null);
        s.save(target.toString());
        assertTrue(Files.isDirectory(target), "保存时应创建目录");
    }

    @Test
    void 目标是文件时拒绝保存且不改配置() throws Exception {
        Path file = tempDir.resolve("not-a-dir.txt");
        Files.writeString(file, "x");
        LogDirSettings s = settings(null);
        Path before = s.current();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> s.save(file.toString()));
        assertTrue(e.getMessage().contains("不是目录"));
        assertEquals(before, s.current(), "失败不应修改当前目录");
    }

    @Test
    void 系统目录被拒绝() {
        String systemRoot = System.getenv("SystemRoot");
        org.junit.jupiter.api.Assumptions.assumeTrue(systemRoot != null && !systemRoot.isBlank());
        Path systemTemp = Path.of(systemRoot, "Temp");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> LogDirSettings.assertNotSystemDir(systemTemp));
        assertTrue(e.getMessage().contains("系统目录"));
    }

    @Test
    void 临时目录可用() {
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                () -> LogDirSettings.assertNotSystemDir(tempDir));
    }

    @Test
    void 空值恢复默认目录() throws Exception {
        LogDirSettings s = settings(null);
        s.save(tempDir.resolve("tmp-logs").toString());
        Path restored = s.save("");
        assertEquals(LogPaths.defaultDir().toAbsolutePath().normalize(), restored);
    }
}