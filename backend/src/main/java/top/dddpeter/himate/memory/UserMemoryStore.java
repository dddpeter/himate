package top.dddpeter.himate.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 本机用户记忆文件存取：~/.himate/USER.md（用户画像）与 ~/.himate/MEMORY.md（跨会话长期记忆）。
 *
 * <p>目录可通过 {@code himate.memory-dir}（支持 ~ 前缀）覆盖，默认 {@code ~/.himate}。
 * MEMORY.md 设有大小上限：追加超限时返回失败，由上层提示模型精简合并，防止无限膨胀。
 */
@Component
public class UserMemoryStore {

    private static final Logger log = LoggerFactory.getLogger(UserMemoryStore.class);

    /** USER.md 上限（用户画像应短小精炼）。 */
    public static final int MAX_USER_BYTES = 8 * 1024;
    /** MEMORY.md 上限（长期记忆防膨胀）。 */
    public static final int MAX_MEMORY_BYTES = 16 * 1024;
    /** 软水位：达到该百分比时 saveMemory 返回结构化预告（仍可写入），提示模型尽快精简。 */
    public static final int SOFT_WATERMARK_PERCENT = 80;

    /**
     * appendMemory 的结构化结果：ok 是否写入成功；usagePercent 写入后用量（0-100，超限时为 100）；
     * autoCompacted 是否在写入前自动合并了重复条目腾出空间。
     */
    public record AppendOutcome(boolean ok, int usagePercent, boolean autoCompacted) {
        static AppendOutcome rejected() {
            return new AppendOutcome(false, 100, false);
        }
    }

    private final Path userMd;
    private final Path memoryMd;

    @org.springframework.beans.factory.annotation.Autowired
    public UserMemoryStore(Environment env) {
        this(resolveBaseDir(env));
    }

    /** 测试与内聚构造：显式指定记忆目录。 */
    UserMemoryStore(Path baseDir) {
        this.userMd = baseDir.resolve("USER.md");
        this.memoryMd = baseDir.resolve("MEMORY.md");
    }

    private static Path resolveBaseDir(Environment env) {
        String configured = env.getProperty("himate.memory-dir");
        String home = System.getProperty("user.home");
        if (configured == null || configured.isBlank()) {
            return Path.of(home, ".himate");
        }
        return configured.startsWith("~")
                ? Path.of(home, configured.substring(1)) : Path.of(configured.trim());
    }

    public Path userPath() {
        return userMd;
    }

    public Path memoryPath() {
        return memoryMd;
    }

    public boolean userExists() {
        return Files.isRegularFile(userMd);
    }

    public boolean memoryExists() {
        return Files.isRegularFile(memoryMd);
    }

    /** 读取 USER.md；缺失或读取失败返回空串。 */
    public String readUser() {
        return read(userMd);
    }

    /** 读取 MEMORY.md；缺失或读取失败返回空串。 */
    public String readMemory() {
        return read(memoryMd);
    }

    /** 覆盖写 USER.md（LIMIT：防模型写入超大文件）。 */
    public synchronized void writeUser(String content) throws IOException {
        int bytes = content.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > MAX_USER_BYTES) {
            throw new IOException("USER.md 超过大小上限 " + MAX_USER_BYTES + " 字节，应精简而非覆盖");
        }
        write(userMd, content);
    }

    /** 覆盖写 MEMORY.md（整体重写/精简合并用；LIMIT：防模型写入超大文件）。 */
    public synchronized void writeMemory(String content) throws IOException {
        int bytes = content.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > MAX_MEMORY_BYTES) {
            throw new IOException("MEMORY.md 超过大小上限 " + MAX_MEMORY_BYTES + " 字节，应精简而非覆盖");
        }
        write(memoryMd, content);
    }

    /**
     * 向 MEMORY.md 追加条目；文件不存在时自动创建。
     *
     * <p>分级水位：低于软水位正常写入并报告用量；超出上限时先做一次纯代码精确去重
     * （合并完全重复的条目）腾出空间再重试，仍超限才拒绝（模型应改走 rewriteMemory）。
     *
     * @return ok=false 表示写入失败（含自动去重后仍超限）
     */
    public synchronized AppendOutcome appendMemory(String entry) throws IOException {
        String normalized = entry.strip();
        String existing = readMemory();
        AppendOutcome direct = tryAppend(existing, normalized);
        if (direct.ok()) {
            return direct;
        }
        // 超限兜底：先合并完全重复条目（不动语义、不删信息），腾出空间后重试一次
        String compacted = dedupeExact(existing);
        if (!compacted.equals(existing)) {
            AppendOutcome retry = tryAppend(compacted, normalized);
            if (retry.ok()) {
                return new AppendOutcome(true, retry.usagePercent(), true);
            }
        }
        return AppendOutcome.rejected();
    }

    private AppendOutcome tryAppend(String existing, String normalizedEntry) throws IOException {
        StringBuilder next = new StringBuilder(existing);
        if (next.isEmpty()) {
            next.append("# 长期记忆\n");
        }
        next.append('\n').append(normalizedEntry);
        int bytes = next.toString().getBytes(StandardCharsets.UTF_8).length;
        if (bytes > MAX_MEMORY_BYTES) {
            return AppendOutcome.rejected();
        }
        Files.createDirectories(memoryMd.getParent());
        Files.writeString(memoryMd, next.toString(), StandardCharsets.UTF_8);
        return new AppendOutcome(true, usagePercent(bytes), false);
    }

    private static int usagePercent(int bytes) {
        return Math.min(100, bytes * 100 / MAX_MEMORY_BYTES);
    }

    /**
     * 纯代码精确去重：按「条目级首行」合并重复条目——首行完全相同的多个列表项只保留内容最长的一个
     * （信息量保底），其余视为重复删除。不调用 LLM、不改写任何保留条目的文字。
     */
    static String dedupeExact(String content) {
        if (content == null || content.isBlank()) {
            return content == null ? "" : content;
        }
        String[] lines = content.split("\n", -1);
        StringBuilder header = new StringBuilder();
        int bodyStart = 0;
        // 头部：首个非空行是标题（# 开头）时保留，其后空行归头部
        if (lines.length > 0 && lines[0].startsWith("#")) {
            header.append(lines[0]).append('\n');
            bodyStart = 1;
            while (bodyStart < lines.length && lines[bodyStart].isBlank()) {
                bodyStart++;
            }
        }
        // 按首行分组条目：列表项（- / *）以自身为一行；空行分隔的段落条目以段落首行为键
        java.util.Map<String, String> entries = new java.util.LinkedHashMap<>();
        StringBuilder current = new StringBuilder();
        String currentKey = null;
        for (int i = bodyStart; i < lines.length; i++) {
            String line = lines[i];
            boolean listItem = line.startsWith("- ") || line.startsWith("* ");
            boolean blank = line.isBlank();
            if (listItem || (blank && currentKey != null)) {
                if (currentKey != null) {
                    mergeEntry(entries, currentKey, current.toString().strip());
                }
                if (listItem) {
                    currentKey = line;
                    current = new StringBuilder(line);
                } else {
                    currentKey = null;
                }
            } else {
                if (currentKey == null && !blank) {
                    currentKey = line;
                    current = new StringBuilder(line);
                }
                if (currentKey != null) {
                    current.append('\n').append(line);
                }
            }
        }
        if (currentKey != null) {
            mergeEntry(entries, currentKey, current.toString().strip());
        }
        StringBuilder result = new StringBuilder(header);
        for (String value : entries.values()) {
            result.append(value).append('\n');
        }
        String out = result.toString().strip();
        return out.equals(content.strip()) ? content : out;
    }

    /** 保留同键中内容最长者（信息量保底）。 */
    private static void mergeEntry(java.util.Map<String, String> entries, String key, String value) {
        String prev = entries.get(key);
        if (prev == null || value.length() > prev.length()) {
            entries.put(key, value);
        }
    }

    private static String read(Path path) {
        if (!Files.isRegularFile(path)) {
            return "";
        }
        try {
            return Files.readString(path, StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            log.warn("记忆文件读取失败 {}: {}", path, e.getMessage());
            return "";
        }
    }

    private static void write(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content.strip(), StandardCharsets.UTF_8);
        log.info("记忆文件已写入: {}（{} bytes）", path, content.getBytes(StandardCharsets.UTF_8).length);
    }
}
