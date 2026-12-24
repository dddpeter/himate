package top.dddpeter.himate.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import jakarta.annotation.PreDestroy;
import top.dddpeter.himate.logging.LogDirSettings;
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
 *   <li>目标不得位于旧根内部（防递归自拷）；目标已存在且非空 → 拒绝（引导先清空）；
 *       系统目录拒绝（对齐日志目录口径，{@link LogDirSettings#assertNotSystemDir}）；</li>
 *   <li>拷贝完成后做第二遍增量补拷（目标侧缺文件 / 大小或 mtime 不一致），消除「拷贝期间写入
 *       旧根 → 指针切到新根后文件留在旧根」的丢失窗口（2026-12-11 评审 P1）；判据刻意不用
 *       「源 mtime &gt; startedAt」——同毫秒写入判不出来，且依赖 FS 时间戳精度；</li>
 *   <li>迁移窗口内避免上传附件/生成媒体（copy 后切换，残余窗口=第二遍扫描期间的毫秒级新写入）——UI 提示；</li>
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
        // 系统目录拒绝（C:\Windows、Program Files 等）：迁移整树拷贝几十万小文件进系统目录
        // 既脏写也可能卡死扫描——对齐日志目录先例（2026-12-11 评审 P3-3）
        LogDirSettings.assertNotSystemDir(target);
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
        try {
            worker.submit(() -> {
                try {
                    log.info("存储迁移开始: {} → {}", src, target);
                    copyTree(src, target);
                    catchUpTree(src, target);
                    storagePaths.set(target.toString());
                    state = State.DONE;
                    log.info("存储迁移完成（{} 个文件）: {}", copiedFiles.get(), target);
                } catch (Exception e) {
                    error = String.valueOf(e.getMessage());
                    state = State.ERROR;
                    log.warn("存储迁移失败: {}", e.getMessage(), e);
                }
            });
        } catch (RuntimeException e) {
            // submit 被拒（如应用关闭中）回滚状态机，避免 state 卡 RUNNING 锁死单飞无法重试
            // （2026-12-11 评审 P3-2：RUNNING 必须只在任务确实接管后才生效）
            state = State.IDLE;
            error = "迁移任务提交失败: " + e.getMessage();
            throw new IllegalStateException(error, e);
        }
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

    /** 递归拷贝：不覆盖已存在文件。包内可见供测试覆盖注入失败。 */
    void copyTree(Path src, Path dst) throws IOException {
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

    /**
     * 第二遍增量补拷（2026-12-11 评审 P1）：第一遍 copyTree 走完后，把第一遍<b>没拷到</b>或
     * <b>拷完之后源又被改</b>的文件补拷到新根，消除「拷贝之后才落盘 → 指针切到新根后文件
     * 永久留在旧根」的丢失窗口。迁移期间 set() 未调用、所有组件仍写旧根——新根侧无新写入，
     * 覆盖拷安全（也顺带把「第一遍拷旧版、之后又被改」的文件覆盖为最新）。
     *
     * <p>判据是<b>目标侧对比</b>（缺文件 / 大小或 mtime 不一致），不是「源 mtime &gt; startedAt」：
     * 后者要求源文件时间戳严格跨过 startedAt 这一刻，文件写入与 startedAt 落在同一毫秒时判不出来
     * （整树迁移毫秒级完成时必然踩中），且依赖底层文件系统的时间戳精度。
     * 残余窗口=本遍扫描期间的新写入，全树增量扫描毫秒级完成，可忽略。
     */
    private void catchUpTree(Path src, Path dst) throws IOException {
        Files.walkFileTree(src, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path targetFile = dst.resolve(src.relativize(file).toString());
                if (needsCatchUp(attrs, targetFile)) {
                    Files.createDirectories(targetFile.getParent());
                    Files.copy(file, targetFile, StandardCopyOption.COPY_ATTRIBUTES,
                            StandardCopyOption.REPLACE_EXISTING);
                    copiedFiles.incrementAndGet();
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * 该文件是否需要补拷：目标侧没有（第一遍扫描之后才落盘），或拷完之后源又被改过
     * （大小/mtime 变了）。
     *
     * <p>mtime 比较用<b>毫秒</b>而非 {@link java.nio.file.attribute.FileTime#equals}：{@code COPY_ATTRIBUTES} 只把
     * mtime 保留到微秒（实测源 {@code ...097282841Z} → 目标 {@code ...097282Z}），
     * 而 {@code FileTime.equals} 按纳秒比——用 equals 会让「没动过的文件」永远判定为不一致，
     * 第二遍把所有文件重拷一遍（实测 copiedFiles 翻倍）。毫秒是所有常见文件系统都能落地的
     * 粒度，也足以识别「拷完又被改」。
     */
    private static boolean needsCatchUp(BasicFileAttributes srcAttrs, Path targetFile) throws IOException {
        if (!Files.exists(targetFile)) {
            return true;
        }
        BasicFileAttributes dstAttrs = Files.readAttributes(targetFile, BasicFileAttributes.class);
        return srcAttrs.size() != dstAttrs.size()
                || srcAttrs.lastModifiedTime().toMillis() != dstAttrs.lastModifiedTime().toMillis();
    }

    @PreDestroy
    void shutdown() {
        worker.shutdownNow();
    }
}
