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
     * @return true 追加成功；false 超出大小上限（应精简合并而非继续追加）
     */
    public synchronized boolean appendMemory(String entry) throws IOException {
        String existing = readMemory();
        StringBuilder next = new StringBuilder(existing);
        if (next.isEmpty()) {
            next.append("# 长期记忆\n");
        }
        next.append('\n').append(entry);
        if (next.toString().getBytes(StandardCharsets.UTF_8).length > MAX_MEMORY_BYTES) {
            return false;
        }
        Files.createDirectories(memoryMd.getParent());
        Files.writeString(memoryMd, next.toString(), StandardCharsets.UTF_8);
        return true;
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
