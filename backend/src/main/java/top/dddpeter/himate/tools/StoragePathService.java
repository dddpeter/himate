package top.dddpeter.himate.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import top.dddpeter.himate.db.SessionMetaStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 存储根目录的运行时可变配置源（2026-12-11 设置页热切）：
 * {@code storage.local-path} 的唯一事实源——附件/媒体/会话记忆/消息副本/Shell 默认
 * 工作目录/files 静态映射全部经 {@link #root()} 现场取值，切路径即时生效、无需重启。
 *
 * <p>持久化：app_config 键 {@link #CONFIG_KEY}；缺省回退 yml/env 的
 * {@code storage.local-path}（桌面版=desktop.env STORAGE_LOCALPATH）。空串值视为
 * 未定制（恢复默认即写空串）。
 */
@Service
public class StoragePathService {

    private static final Logger log = LoggerFactory.getLogger(StoragePathService.class);

    public static final String CONFIG_KEY = "storage.local.path";

    private final SessionMetaStore metaStore;
    /** yml/env 兜底值（用户未定制时使用；恢复默认回退到这里）。 */
    private final String fallbackPath;
    private volatile Path root;
    private volatile boolean customized;

    public StoragePathService(SessionMetaStore metaStore,
                              @Value("${storage.local-path:/data/files}") String fallbackPath) {
        this.metaStore = metaStore;
        this.fallbackPath = fallbackPath == null || fallbackPath.isBlank()
                ? "/data/files" : fallbackPath;
        String saved = metaStore.getConfig(CONFIG_KEY);
        this.customized = saved != null && !saved.isBlank();
        this.root = normalize(this.customized ? saved : this.fallbackPath);
        ensureDir(this.root, "存储根目录");
        log.info("存储根目录: {}（{}）", this.root, this.customized ? "用户设置" : "默认（yml/env）");
    }

    /** 当前存储根（所有消费方每次现场调用，不缓存 Path 成员）。 */
    public Path root() {
        return root;
    }

    public boolean customized() {
        return customized;
    }

    /** yml/env 兜底路径（设置页「恢复默认」的展示与目标）。 */
    public String fallbackPath() {
        return fallbackPath;
    }

    /**
     * 切换存储根：目录会被创建；持久化到 app_config 并 volatile 立即生效。
     * 目录非空时调用方应引导走迁移流程（本方法不强制空目录）。
     *
     * @return 归一化后的新路径
     */
    public Path set(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("路径不能为空");
        }
        Path next = normalize(rawPath);
        if (next.equals(root)) {
            throw new IllegalArgumentException("与当前存储目录相同");
        }
        ensureDir(next, "新存储目录");
        metaStore.putConfig(CONFIG_KEY, next.toString());
        root = next;
        customized = true;
        log.info("存储根目录已切换: {}", next);
        return next;
    }

    /** 恢复默认（yml/env 值）：清空 app_config 定制值并切回。 */
    public Path resetToDefault() {
        metaStore.putConfig(CONFIG_KEY, "");
        customized = false;
        Path def = normalize(fallbackPath);
        ensureDir(def, "默认存储目录");
        root = def;
        log.info("存储根目录已恢复默认: {}", def);
        return def;
    }

    private static Path normalize(String raw) {
        return Paths.get(raw.trim()).toAbsolutePath().normalize();
    }

    private static void ensureDir(Path dir, String label) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalArgumentException(label + "无法创建: " + dir + "（" + e.getMessage() + "）");
        }
    }
}
