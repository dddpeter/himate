package top.dddpeter.himate.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.FileVisitResult;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 存储根迁移（2026-12-11 设置页「迁移并切换」）：后台单线程把旧根整树拷入新根
 * （memory/、legacy sessions/、根下散文件附件媒体），完成后切换存储根指针。
 *
 * <p>安全边界：
 * <ul>
 *   <li>拷贝<b>不覆盖</b>已存在文件——迁移窗口内的新写入（新根侧）不会被旧数据盖掉；</li>
 *   <li>目标不得位于旧根内部（防递归自拷）；目标已存在且非空 → 拒绝（引导先清空）；</li>
 *   <li>迁移窗口内避免上传附件/生成媒体（copy 后切换，窗口内的旧根新写入不会跟迁）——UI 提示；</li>
 *   <li>单飞：RUNNING 中拒绝再次 start；失败置 ERROR 可重试（已拷文件因不覆盖天然幂等）。</li>
 * </ul>
 */
@Service
public class StorageMigrationService {

    private static final Logger log = LoggerFactory.getLogger(StorageMigrationService.class);

    public enum State { IDLE, RUNNING, DONE, ERROR }

    private final StoragePathService storagePaths;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "storage-migration");
        t.setDaemon(true);
        return t;
    });

    private volatile State state = State.IDLE;
    private volatile Path from;
    private volatile Path to;
    private volatile String error;
    private final AtomicInteger copiedFiles = new AtomicInteger();
    private volatile long startedAt;

    public StorageMigrationService(StoragePathService storagePaths) {
        this.storagePaths = storagePaths;
    }

    /**
     * 启动迁移：校验目标（非当前根、不在当前根内部、不存在或为空目录）后后台拷贝。
     *
     * @return 启动确认（state=running）
     */
    public synchronized Map<String, Object> start(String rawTarget) {
        if (state == State.RUNNING) {
            throw new IllegalStateException("已有迁移在进行中");
        }
        if (rawTarget == null || rawTarget.isBlank()) {
            throw new IllegalArgumentException("目标路径不能为空");
        }
        Path target = Paths.get(rawTarget.trim()).toAbsolutePath().normalize();
        Path old = storagePaths.root();
        if (target.equals(old)) {
            throw new IllegalArgumentException("与当前存储目录相同");
        }
        if (target.startsWith(old)) {
            throw new IllegalArgumentException("目标目录不能位于当前存储目录内部");
        }
        if (Files.exists(target)) {
            if (!Files.isDirectory(target)) {
                throw new IllegalArgumentException("目标路径不是目录: " + target);
            }
            try (var stream = Files.list(target)) {
                if (stream.findAny().isPresent()) {
                    throw new IllegalArgumentException("目标目录非空（" + target + "）——请先清空或改用新目录");
                }
            } catch (IOException e) {
                throw new IllegalArgumentException("目标目录不可读: " + target);
            }
        }
        try {
            Files.createDirectories(target);
        } catch (IOException e) {
            throw new IllegalArgumentException("目标目录无法创建: " + target + "（" + e.getMessage() + "）");
        }
        state = State.RUNNING;
        error = null;
        copiedFiles.set(0);
        from = old;
        to = target;
        startedAt = System.currentTimeMillis();
        Path src = old;
        worker.submit(() -> {
            try {
                log.info("存储迁移开始: {} → {}", src, target);
                copyTree(src, target);
                storagePaths.set(target.toString());
                state = State.DONE;
                log.info("存储迁移完成（{} 个文件）: {}", copiedFiles.get(), target);
            } catch (Exception e) {
                error = String.valueOf(e.getMessage());
                state = State.ERROR;
                log.warn("存储迁移失败: {}", e.getMessage(), e);
            }
        });
        return status();
    }

    /** 迁移状态快照（设置页轮询）。 */
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", state.name().toLowerCase());
        out.put("copiedFiles", copiedFiles.get());
        out.put("from", from == null ? null : from.toString());
        out.put("to", to == null ? null : to.toString());
        out.put("startedAt", startedAt);
        out.put("error", error);
        return out;
    }

    /** 递归拷贝：不覆盖已存在文件（迁移窗口内新根侧的新写入优先）。 */
    private void copyTree(Path src, Path dst) throws IOException {
        Files.walkFileTree(src, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(dst.resolve(src.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path targetFile = dst.resolve(src.relativize(file).toString());
                if (!Files.exists(targetFile)) {
                    Files.copy(file, targetFile, StandardCopyOption.COPY_ATTRIBUTES);
                    copiedFiles.incrementAndGet();
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    @PreDestroy
    void shutdown() {
        worker.shutdownNow();
    }
}
