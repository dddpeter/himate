package top.dddpeter.himate.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 项目级记忆存取：{项目主目录}/.agents/MEMORY.md。
 *
 * <p>与会话归属的项目目录绑定（而非全局 ~/.himate），由 {@link UserMemoryTools} 在项目会话里
 * 自动路由写入；读取侧经 AssistantRegistry 注入「项目记忆」段落 + recallProjectMemory 工具。
 * 与用户级 {@link UserMemoryStore} 同口径：16KB 上限、80% 软水位、追加时整条精确去重、
 * 超限提示 rewrite。任何读取失败一律返回空串降级，不阻断聊天。
 */
public class ProjectMemoryStore {

    private static final Logger log = LoggerFactory.getLogger(ProjectMemoryStore.class);

    /** 项目记忆目录（相对项目主目录）。 */
    static final Path AGENTS_DIR = Path.of(".agents");
    /** 默认记忆文件（saveMemory 追加落点；同目录其余 *.md 为主题拆分文件，读取侧一并聚合）。 */
    static final Path MEMORY_FILE = AGENTS_DIR.resolve("MEMORY.md");
    /** 聚合读取的文件名排除清单：README.md 是目录说明不是记忆。 */
    static final String README = "README.md";

    /** 项目记忆上限（同用户级 MEMORY.md，指单文件）。 */
    public static final int MAX_MEMORY_BYTES = 16 * 1024;
    /** 聚合读取的单文件上限（防把巨型文档当记忆读进内存；普通记忆文件远小于此值）。 */
    public static final int MAX_FILE_BYTES = 64 * 1024;
    /** 软水位：达到该百分比时写入侧返回结构化预告（仍可写入），提示模型尽快精简。 */
    public static final int SOFT_WATERMARK_PERCENT = 80;

    private final Path projectRoot;

    /** 项目主目录（绝对路径）。调用方保证非空。 */
    public ProjectMemoryStore(Path projectRoot) {
        this.projectRoot = projectRoot;
    }

    public Path memoryPath() {
        return projectRoot.resolve(MEMORY_FILE);
    }

    /** 项目记忆目录（绝对路径）；不存在返回 null。 */
    Path agentsDirOrNull() {
        Path dir = projectRoot.resolve(AGENTS_DIR);
        return Files.isDirectory(dir) ? dir : null;
    }

    /** 项目记忆文件是否存在。 */
    public boolean exists() {
        return Files.isRegularFile(memoryPath());
    }

    /** 读取项目记忆全文；缺失或读取失败返回空串。 */
    public String read() {
        if (!Files.isRegularFile(memoryPath())) {
            return "";
        }
        try {
            return Files.readString(memoryPath(), StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            log.warn("项目记忆读取失败 {}: {}", memoryPath(), e.getMessage());
            return "";
        }
    }

    /** 覆盖写（整体重写/精简合并用；LIMIT：防模型写入超大文件）。覆盖前自动备份旧内容（保留最近 3 份）。 */
    public synchronized void write(String content) throws IOException {
        int bytes = content.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > MAX_MEMORY_BYTES) {
            throw new IOException("项目记忆超过大小上限 " + MAX_MEMORY_BYTES + " 字节，应精简而非覆盖");
        }
        UserMemoryStore.backupBeforeOverwrite(memoryPath());
        Files.createDirectories(memoryPath().getParent());
        Files.writeString(memoryPath(), content.strip(), StandardCharsets.UTF_8);
        log.info("项目记忆已写入: {}（{} bytes）", memoryPath(), bytes);
    }

    /**
     * 聚合读取 .agents 目录下全部 *.md（文件名升序，README.md 除外），返回「文件名 → 全文」。
     * 目录不存在/为空/单个文件读取失败一律跳过；结果保序稳定（同名文件内容每次读取一致）。
     * 单文件超 {@link #MAX_FILE_BYTES} 跳过（防把巨型文档当记忆读进内存）。
     */
    public java.util.LinkedHashMap<String, String> readAll() {
        java.util.LinkedHashMap<String, String> result = new java.util.LinkedHashMap<>();
        Path dir = agentsDirOrNull();
        if (dir == null) {
            return result;
        }
        List<Path> files;
        try (var stream = Files.list(dir)) {
            files = stream.filter(p -> p.getFileName().toString().endsWith(".md")
                            && !p.getFileName().toString().equals(README))
                    .sorted(java.util.Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            log.debug("项目记忆目录列举失败: {} error={}", dir, e.getMessage());
            return result;
        }
        for (Path p : files) {
            String name = p.getFileName().toString();
            try {
                if (Files.size(p) > MAX_FILE_BYTES) {
                    log.debug("项目记忆文件过大，跳过: {} ({} bytes)", p, Files.size(p));
                    continue;
                }
                String text = Files.readString(p, StandardCharsets.UTF_8).strip();
                if (!text.isEmpty()) {
                    result.put(name, text);
                }
            } catch (IOException e) {
                log.debug("项目记忆文件读取失败，跳过: {} error={}", p, e.getMessage());
            }
        }
        return result;
    }

    /**
     * 向项目记忆追加条目；文件不存在时自动创建（含 .agents 目录）。
     *
     * <p>分级水位同用户级：低于软水位正常写入并报告用量；超限时先做一次纯代码精确去重
     * （合并完全重复条目）腾空间再重试，仍超限才拒绝（模型应改走 rewriteProjectMemory）。
     */
    public synchronized UserMemoryStore.AppendOutcome append(String entry) throws IOException {
        String normalized = entry.strip();
        String existing = read();
        UserMemoryStore.AppendOutcome direct = tryAppend(existing, normalized);
        if (direct.ok()) {
            return direct;
        }
        // 超限兜底：先合并完全重复条目（不动语义、不删信息），腾出空间后重试一次
        String compacted = UserMemoryStore.dedupeExact(existing);
        if (!compacted.equals(existing)) {
            UserMemoryStore.AppendOutcome retry = tryAppend(compacted, normalized);
            if (retry.ok()) {
                return new UserMemoryStore.AppendOutcome(true, retry.usagePercent(), true);
            }
        }
        return UserMemoryStore.AppendOutcome.rejected();
    }

    private UserMemoryStore.AppendOutcome tryAppend(String existing, String normalizedEntry) throws IOException {
        StringBuilder next = new StringBuilder(existing);
        if (next.isEmpty()) {
            next.append("# 项目记忆\n");
        }
        next.append('\n').append(normalizedEntry);
        int bytes = next.toString().getBytes(StandardCharsets.UTF_8).length;
        if (bytes > MAX_MEMORY_BYTES) {
            return UserMemoryStore.AppendOutcome.rejected();
        }
        Files.createDirectories(memoryPath().getParent());
        Files.writeString(memoryPath(), next.toString(), StandardCharsets.UTF_8);
        return new UserMemoryStore.AppendOutcome(true, usagePercent(bytes), false);
    }

    private static int usagePercent(int bytes) {
        return Math.min(100, bytes * 100 / MAX_MEMORY_BYTES);
    }
}
