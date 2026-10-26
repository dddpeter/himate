package com.example.digitalemployee.memory;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.ChatMessageSerializer;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话记忆文件持久化：JSON 落盘 {@code {storage.local-path}/memory/{sessionId}.json}。
 *
 * <p>序列化复用 LangChain4j 内置 {@link ChatMessageSerializer}，保留 20 条窗口语义
 * （窗口裁剪由 MessageWindowChatMemory 在 updateMessages 时完成，落盘即最终状态）。
 */
@Component
public class FileChatMemoryStore implements ChatMemoryStore {

    private static final Logger log = LoggerFactory.getLogger(FileChatMemoryStore.class);

    private final Path memoryDir;
    /** 写缓存：sessionId → 已加载消息（避免每次读取都反序列化）。 */
    private final Map<String, List<ChatMessage>> cache = new ConcurrentHashMap<>();

    public FileChatMemoryStore(@Value("${storage.local-path:/data/files}") String storagePath) {
        this.memoryDir = Path.of(storagePath, "memory");
        try {
            Files.createDirectories(memoryDir);
        } catch (IOException e) {
            log.warn("记忆目录创建失败，记忆将仅存内存: {}", e.getMessage());
        }
        log.info("FileChatMemoryStore 初始化: {}", memoryDir);
    }

    @Override
    public List<ChatMessage> getMessages(Object memoryId) {
        return cache.computeIfAbsent(memoryId.toString(), id -> {
            Path file = memoryDir.resolve(safeFileName(id) + ".json");
            if (!Files.exists(file)) {
                return List.of();
            }
            try {
                return ChatMessageDeserializer.messagesFromJson(Files.readString(file));
            } catch (Exception e) {
                log.warn("记忆文件读取失败（按空处理）: {} - {}", file, e.getMessage());
                return List.of();
            }
        });
    }

    @Override
    public void updateMessages(Object memoryId, List<ChatMessage> messages) {
        String id = memoryId.toString();
        cache.put(id, messages);
        Path file = memoryDir.resolve(safeFileName(id) + ".json");
        try {
            Files.writeString(file, ChatMessageSerializer.messagesToJson(messages));
        } catch (IOException e) {
            log.warn("记忆文件写入失败: {} - {}", file, e.getMessage());
        }
    }

    @Override
    public void deleteMessages(Object memoryId) {
        String id = memoryId.toString();
        cache.remove(id);
        try {
            Files.deleteIfExists(memoryDir.resolve(safeFileName(id) + ".json"));
        } catch (IOException e) {
            log.warn("记忆文件删除失败: {}", e.getMessage());
        }
    }

    /** 会话 ID 限定为文件名安全字符（UUID 场景天然满足，防路径穿越）。 */
    private static String safeFileName(String id) {
        return id.replaceAll("[^a-zA-Z0-9._-]", "_");
    }
}
