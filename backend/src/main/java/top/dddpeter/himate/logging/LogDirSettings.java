package top.dddpeter.himate.logging;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.SessionMetaStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 日志输出目录（运行期可改）：存 SQLite {@code app_config}，env/配置项只作首次默认值。
 *
 * <p>与模型档案、共享记忆配置同一语义：管理界面保存过之后，env 变更不再生效。
 * 保存时先校验目录可用（能创建、可写），校验失败直接抛 {@link IllegalArgumentException}，
 * 不动既有配置——避免把日志写到不可写路径导致后续日志全丢。
 *
 * <p>{@link #save(String)} 只负责落库与更新快照；实际切换 logback 输出目录由
 * {@link LogbackRelocator} 完成（控制器按「先落库再切换，切换失败回滚」的顺序调用）。
 */
@Component
public class LogDirSettings {

    private static final Logger log = LoggerFactory.getLogger(LogDirSettings.class);

    /** app_config 中的配置键。 */
    public static final String CONFIG_KEY = "logging.dir";

    private final SessionMetaStore store;
    private final Path fallback;

    private volatile Path current;
    /** 当前目录来源：db / env / default。 */
    private volatile String source;

    public LogDirSettings(SessionMetaStore store, Environment env) {
        this.store = store;
        String raw = store.getConfig(CONFIG_KEY);
        if (raw != null && !raw.isBlank()) {
            this.current = LogPaths.normalize(raw);
            this.source = "db";
        } else {
            this.current = LogPaths.normalize(env.getProperty(LogPaths.PROPERTY));
            this.source = "env";
        }
        this.fallback = current;
        log.info("日志目录: {}（来源: {}）", current, source);
    }

    /** 当前生效的日志目录（绝对路径）。 */
    public Path current() {
        return current;
    }

    /** 当前目录来源（db/env）。 */
    public String source() {
        return source;
    }

    /** 内置默认目录（{@code ~/.himate/logs}），供界面「恢复默认」展示。 */
    public Path defaultDir() {
        return LogPaths.defaultDir().toAbsolutePath().normalize();
    }

    /**
     * 校验并保存新目录（空值 = 恢复默认目录）。
     *
     * @return 保存后的绝对路径
     * @throws IllegalArgumentException 路径不可用（存在但不是目录、无法创建、不可写）
     */
    public Path save(String raw) {
        Path resolved = LogPaths.normalize(raw);
        ensureUsable(resolved);
        store.putConfig(CONFIG_KEY, resolved.toString());
        this.current = resolved;
        this.source = "db";
        log.info("日志目录已更新: {}（来源: db）", resolved);
        return resolved;
    }

    /** 恢复默认目录（删除库内配置，回到 env/默认口径）。 */
    public Path reset() {
        Path resolved = fallback;
        store.putConfig(CONFIG_KEY, resolved.toString());
        this.current = resolved;
        this.source = "db";
        log.info("日志目录已恢复默认: {}", resolved);
        return resolved;
    }

    /** 目录可用性校验：存在则必须是目录，且能创建与写入临时文件。 */
    public static void ensureUsable(Path dir) {
        if (Files.exists(dir) && !Files.isDirectory(dir)) {
            throw new IllegalArgumentException("目标路径已存在且不是目录：" + dir);
        }
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalArgumentException("无法创建目录：" + dir + "（" + e.getMessage() + "）");
        }
        try {
            Path probe = Files.createTempFile(dir, ".himate-log-probe", ".tmp");
            Files.deleteIfExists(probe);
        } catch (IOException e) {
            throw new IllegalArgumentException("目录不可写：" + dir + "（" + e.getMessage() + "）");
        }
    }
}