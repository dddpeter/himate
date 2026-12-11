package top.dddpeter.himate.memory;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.ChatMessageSerializer;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.tools.StoragePathService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话记忆文件持久化：JSON 落盘 {@code {storage.local-path}/memory/{sessionId}.json}。
 *
 * <p>序列化复用 LangChain4j 内置 {@link ChatMessageSerializer}。窗口内容由
 * {@link AutoCompactingChatMemory} 管理（自动压缩 + 200 条硬上限），落盘即最终状态。
 *
 * <p>数据保全约定：
 * <ul>
 *   <li>写入先落同目录临时文件，再原子替换，避免磁盘满/中断留下半截 JSON；</li>
 *   <li>读取解析失败时把损坏文件改名为 {@code .corrupt-<时间戳>} 备份后再按空处理，
 *       不让下一次写入把唯一副本静默覆盖；</li>
 *   <li>内存缓存有上限，避免历史会话无限堆积（被淘汰的会话下次从磁盘重新加载）。</li>
 * </ul>
 */
@Component
public class FileChatMemoryStore implements ChatMemoryStore {

    private static final Logger log = LoggerFactory.getLogger(FileChatMemoryStore.class);

    /** 内存缓存上限：超过后淘汰一个旧条目（缓存可重建，不影响落盘数据）。 */
    static final int MAX_CACHE_ENTRIES = 512;

    /** 写缓存：sessionId → 已加载消息（避免每次读取都反序列化）。 */
    private final Map<String, List<ChatMessage>> cache = new ConcurrentHashMap<>();

    private final StoragePathService storagePaths;

    public FileChatMemoryStore(StoragePathService storagePaths) {
        this.storagePaths = storagePaths;
        log.info("FileChatMemoryStore 初始化: {}", memoryDir());
    }

    /** 记忆目录（运行时可变：设置页切存储根后跟随新根，2026-12-11）。 */
    private Path memoryDir() {
        return storagePaths.root().resolve("memory");
    }

    /** 写路径上的目录确保（幂等）：切根后首笔写入自动在新根建 memory/。 */
    private Path ensureMemoryDir() {
        Path dir = memoryDir();
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            log.warn("记忆目录创建失败，记忆将仅存内存: {}", e.getMessage());
        }
        return dir;
    }

    @Override
    public List<ChatMessage> getMessages(Object memoryId) {
        String id = memoryId.toString();
        List<ChatMessage> loaded = cache.computeIfAbsent(id, this::loadFromDisk);
        evictIfNeeded(id);
        return loaded;
    }

    @Override
    public void updateMessages(Object memoryId, List<ChatMessage> messages) {
        String id = memoryId.toString();
        cache.put(id, messages);
        evictIfNeeded(id);
        Path file = ensureMemoryDir().resolve(safeFileName(id) + ".json");
        // 临时文件 + 原子替换：磁盘满/中断时原文件保持完整，不会留下半截 JSON。
        // tmp 名带随机后缀：两个写者（幽灵流与新流并发窗口）共享同名 tmp 会互相踩——
        // 一方刚写完另一方再写、或 move 走了对方刚写的半截内容
        Path tmp = file.resolveSibling(file.getFileName() + "." + java.util.UUID.randomUUID() + ".tmp");
        try {
            Files.writeString(tmp, ChatMessageSerializer.messagesToJson(messages));
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception atomicUnsupported) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            log.warn("记忆文件写入失败: {} - {}", file, e.getMessage());
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
            }
        }
    }

    @Override
    public void deleteMessages(Object memoryId) {
        String id = memoryId.toString();
        cache.remove(id);
        try {
            Files.deleteIfExists(memoryDir().resolve(safeFileName(id) + ".json"));
        } catch (IOException e) {
            log.warn("记忆文件删除失败: {}", e.getMessage());
        }
    }

    /** 从磁盘加载；解析失败先备份损坏文件，再按空处理（不覆盖唯一副本）。 */
    private List<ChatMessage> loadFromDisk(String id) {
        Path file = ensureMemoryDir().resolve(safeFileName(id) + ".json");
        if (!Files.exists(file)) {
            return List.of();
        }
        try {
            return ChatMessageDeserializer.messagesFromJson(Files.readString(file));
        } catch (Exception e) {
            log.warn("记忆文件读取失败，已备份损坏文件并按空处理: {} - {}", file, e.getMessage());
            quarantine(file);
            return List.of();
        }
    }

    /** 把损坏文件改名为 {@code .corrupt-<时间戳>}，保留现场供人工恢复。 */
    private void quarantine(Path file) {
        Path backup = file.resolveSibling(file.getFileName() + ".corrupt-" + System.currentTimeMillis());
        try {
            Files.move(file, backup, StandardCopyOption.REPLACE_EXISTING);
            log.warn("损坏的记忆文件已备份: {} → {}", file, backup);
        } catch (IOException e) {
            log.error("损坏的记忆文件备份失败（原文件保留）: {} - {}", file, e.getMessage());
        }
    }

    /** 缓存超过上限时淘汰一个非当前条目（缓存可重建，淘汰不影响落盘数据）。 */
    private void evictIfNeeded(String keepId) {
        if (cache.size() <= MAX_CACHE_ENTRIES) {
            return;
        }
        for (String key : cache.keySet()) {
            if (!key.equals(keepId) && cache.remove(key) != null) {
                return;
            }
        }
    }

    /** 会话 ID 限定为文件名安全字符（UUID 场景天然满足，防路径穿越）。 */
    private static String safeFileName(String id) {
        return id.replaceAll("[^a-zA-Z0-9._-]", "_");
    }
}
