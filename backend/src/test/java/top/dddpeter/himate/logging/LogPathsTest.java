package top.dddpeter.himate.logging;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LogPaths 单测：~ 展开、空值回落默认目录、绝对路径归一化。
 */
class LogPathsTest {

    @Test
    void 空值使用默认目录() {
        Path home = Path.of(System.getProperty("user.home"));
        assertEquals(home.resolve(".himate").resolve("logs"), LogPaths.expand(null));
        assertEquals(home.resolve(".himate").resolve("logs"), LogPaths.expand("   "));
        assertEquals(LogPaths.defaultDir(), LogPaths.expand(""));
    }

    @Test
    void 展开波浪号前缀() {
        Path home = Path.of(System.getProperty("user.home"));
        assertEquals(home, LogPaths.expand("~"));
        assertEquals(home.resolve("logs"), LogPaths.expand("~/logs"));
        assertEquals(home.resolve("a/b"), LogPaths.expand("~/a/b"));
    }

    @Test
    void 绝对路径原样保留并归一化() {
        Path abs = Path.of(System.getProperty("user.home"), "logs", "app");
        assertEquals(abs, LogPaths.expand(abs.toString()));
        Path normalized = LogPaths.normalize(abs + "/../app");
        assertEquals(abs, normalized);
        assertTrue(normalized.isAbsolute());
    }

    @Test
    void 相对路径归一化为绝对路径() {
        Path p = LogPaths.normalize("logs/test");
        assertTrue(p.isAbsolute());
        assertTrue(p.endsWith(Path.of("logs", "test")));
    }
}