package top.dddpeter.himate.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy;
import ch.qos.logback.core.util.FileSize;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LogbackRelocator 单测：用独立 LoggerContext 建滚动文件 appender，验证重定向到新目录、
 * 滚动模板随之更新，且不触碰全局 LoggerFactory。
 *
 * <p>每个用例结束后 {@code ctx.stop()} 释放文件句柄——Windows 上未关闭的 appender 会让
 * {@code @TempDir} 清理失败。
 */
class LogbackRelocatorTest {

    /** 用 target/ 下的临时目录而非 @TempDir：logback appender 在 Windows 上可能延迟释放句柄。 */
    private final Path tempDir = Path.of("target", "log-relocate-" + UUID.randomUUID()).toAbsolutePath();

    private final List<LoggerContext> contexts = new ArrayList<>();

    @AfterEach
    void stopContexts() {
        for (LoggerContext ctx : contexts) {
            ctx.stop();
        }
        contexts.clear();
        // 尽力清理，删除失败不影响用例结果（句柄可能仍在 OS 层延迟释放）
        try (Stream<Path> walk = Files.walk(tempDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                    // 忽略
                }
            });
        } catch (Exception ignored) {
            // 目录不存在等场景忽略
        }
    }

    private RollingFileAppender<ILoggingEvent> addAppender(LoggerContext ctx, Path dir, String name, String base) {
        RollingFileAppender<ILoggingEvent> appender = new RollingFileAppender<>();
        appender.setContext(ctx);
        appender.setName(name);
        appender.setFile(dir.resolve(base + ".log").toString());
        SizeAndTimeBasedRollingPolicy<ILoggingEvent> policy = new SizeAndTimeBasedRollingPolicy<>();
        policy.setContext(ctx);
        policy.setFileNamePattern(dir.toString().replace('\\', '/') + "/" + base + ".%d{yyyy-MM-dd}.%i.log");
        policy.setMaxFileSize(FileSize.valueOf("1MB"));
        policy.setParent(appender);
        policy.start();
        appender.setRollingPolicy(policy);
        appender.start();
        ctx.getLogger(Logger.ROOT_LOGGER_NAME).addAppender(appender);
        return appender;
    }

    private LoggerContext newContext(String name) {
        LoggerContext ctx = new LoggerContext();
        ctx.setName("test-" + name);
        ctx.getLogger(Logger.ROOT_LOGGER_NAME).setLevel(Level.INFO);
        contexts.add(ctx);
        return ctx;
    }

    @SuppressWarnings("unchecked")
    private static RollingFileAppender<ILoggingEvent> appender(LoggerContext ctx, String name) {
        return (RollingFileAppender<ILoggingEvent>) ctx.getLogger(Logger.ROOT_LOGGER_NAME).getAppender(name);
    }

    private static boolean pointsTo(String file, Path dir) {
        return file != null && file.replace('\\', '/').contains(dir.toString().replace('\\', '/') + "/");
    }

    @Test
    void 重定向后文件与滚动模板指向新目录() throws Exception {
        Path oldDir = Files.createDirectories(tempDir.resolve("old"));
        Path newDir = Files.createDirectories(tempDir.resolve("new"));
        LoggerContext ctx = newContext("main");
        addAppender(ctx, oldDir, "FILE", LogbackRelocator.APP_FILE_BASE);
        assertTrue(pointsTo(appender(ctx, "FILE").getFile(), oldDir), "初始指向旧目录");

        assertTrue(new LogbackRelocator().relocate(ctx, newDir), "存在文件 appender 时应返回 true");

        RollingFileAppender<ILoggingEvent> after = appender(ctx, "FILE");
        assertTrue(pointsTo(after.getFile(), newDir), "主 appender 应指向新目录: " + after.getFile());
        assertTrue(after.getFile().endsWith(LogbackRelocator.APP_FILE_BASE + ".log"));

        SizeAndTimeBasedRollingPolicy<?> policy = (SizeAndTimeBasedRollingPolicy<?>) after.getRollingPolicy();
        assertTrue(pointsTo(policy.getFileNamePattern(), newDir), "滚动模板应跟着改: " + policy.getFileNamePattern());
        assertTrue(policy.getFileNamePattern().endsWith(LogbackRelocator.APP_FILE_BASE + ".%d{yyyy-MM-dd}.%i.log"));
    }

    @Test
    void 错误日志按自己的基名重定向() throws Exception {
        Path oldDir = Files.createDirectories(tempDir.resolve("old2"));
        Path newDir = Files.createDirectories(tempDir.resolve("new2"));
        LoggerContext ctx = newContext("error");
        addAppender(ctx, oldDir, "ERROR_FILE", LogbackRelocator.ERROR_FILE_BASE);

        new LogbackRelocator().relocate(ctx, newDir);

        RollingFileAppender<ILoggingEvent> after = appender(ctx, "ERROR_FILE");
        assertTrue(pointsTo(after.getFile(), newDir));
        assertTrue(after.getFile().endsWith(LogbackRelocator.ERROR_FILE_BASE + ".log"));
        SizeAndTimeBasedRollingPolicy<?> policy = (SizeAndTimeBasedRollingPolicy<?>) after.getRollingPolicy();
        assertTrue(policy.getFileNamePattern().contains(LogbackRelocator.ERROR_FILE_BASE));
    }

    @Test
    void 没有文件appender时返回false() {
        LoggerContext ctx = newContext("empty");
        assertFalse(new LogbackRelocator().relocate(ctx, tempDir));
    }

    @Test
    void 两个appender同时切换() throws Exception {
        Path oldDir = Files.createDirectories(tempDir.resolve("old3"));
        Path newDir = Files.createDirectories(tempDir.resolve("new3"));
        LoggerContext ctx = newContext("both");
        addAppender(ctx, oldDir, "FILE", LogbackRelocator.APP_FILE_BASE);
        addAppender(ctx, oldDir, "ERROR_FILE", LogbackRelocator.ERROR_FILE_BASE);

        new LogbackRelocator().relocate(ctx, newDir);

        assertTrue(pointsTo(appender(ctx, "FILE").getFile(), newDir));
        assertTrue(pointsTo(appender(ctx, "ERROR_FILE").getFile(), newDir));
    }

    @Test
    void dev基名重定向后保真() throws Exception {
        Path oldDir = Files.createDirectories(tempDir.resolve("old5"));
        Path newDir = Files.createDirectories(tempDir.resolve("new5"));
        LoggerContext ctx = newContext("dev");
        // dev 形态：文件基名是 himate-dev（appender 名仍是 FILE——名字只兜底，不再参与基名判定）
        addAppender(ctx, oldDir, "FILE", LogDirEnvironmentPostProcessor.DEV_FILE_BASE);

        new LogbackRelocator().relocate(ctx, newDir);

        RollingFileAppender<ILoggingEvent> after = appender(ctx, "FILE");
        assertTrue(after.getFile().endsWith(LogDirEnvironmentPostProcessor.DEV_FILE_BASE + ".log"),
                "dev 基名重定向后应保真: " + after.getFile());
        SizeAndTimeBasedRollingPolicy<?> policy = (SizeAndTimeBasedRollingPolicy<?>) after.getRollingPolicy();
        assertTrue(policy.getFileNamePattern().contains(LogDirEnvironmentPostProcessor.DEV_FILE_BASE),
                "dev 滚动模板应保真: " + policy.getFileNamePattern());
    }

    @Test
    void 名字缺失时按文件名识别基名() throws Exception {
        Path oldDir = Files.createDirectories(tempDir.resolve("old4"));
        Path newDir = Files.createDirectories(tempDir.resolve("new4"));
        LoggerContext ctx = newContext("noname");
        // 有滚动策略（真实配置必然如此）但不设 name：基名只能从文件名推断
        RollingFileAppender<ILoggingEvent> appender = new RollingFileAppender<>();
        appender.setContext(ctx);
        appender.setFile(oldDir.resolve(LogbackRelocator.ERROR_FILE_BASE + ".log").toString());
        SizeAndTimeBasedRollingPolicy<ILoggingEvent> policy = new SizeAndTimeBasedRollingPolicy<>();
        policy.setContext(ctx);
        policy.setFileNamePattern(oldDir.toString().replace('\\', '/') + "/" + LogbackRelocator.ERROR_FILE_BASE + ".%d{yyyy-MM-dd}.%i.log");
        policy.setMaxFileSize(FileSize.valueOf("1MB"));
        policy.setParent(appender);
        policy.start();
        appender.setRollingPolicy(policy);
        appender.start();
        ctx.getLogger(Logger.ROOT_LOGGER_NAME).addAppender(appender);

        new LogbackRelocator().relocate(ctx, newDir);

        String file = LogbackRelocator.currentFile(appender);
        assertTrue(file != null && file.endsWith("himate-error.log"), "不应被改名为主日志: " + file);
        assertTrue(pointsTo(file, newDir));
    }
}