package top.dddpeter.himate.memory;

import static org.mockito.Mockito.mock;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.tools.StoragePathService;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * FileChatMemoryStore 单测：正常写入读回、损坏文件先备份再按空处理（不静默覆盖唯一副本）。
 */
class FileChatMemoryStoreTest {

    @TempDir
    Path tempDir;

    @Test
    void 写入后可从磁盘读回() {
        FileChatMemoryStore store = new FileChatMemoryStore(new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), tempDir.toString()));
        store.updateMessages("s1", List.of(UserMessage.from("你好")));

        // 换一个新实例（无缓存）验证确实落盘且可反序列化
        FileChatMemoryStore reloaded = new FileChatMemoryStore(new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), tempDir.toString()));
        assertEquals(1, reloaded.getMessages("s1").size());
    }

    @Test
    void 损坏文件先备份再按空处理() throws Exception {
        FileChatMemoryStore store = new FileChatMemoryStore(new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), tempDir.toString()));
        store.updateMessages("s2", List.of(UserMessage.from("原始内容")));

        Path file = tempDir.resolve("memory").resolve("s2.json");
        Files.writeString(file, "{ 这不是合法 JSON", StandardCharsets.UTF_8);

        // 新实例（无缓存）读取时必须走解析失败分支
        FileChatMemoryStore reloaded = new FileChatMemoryStore(new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), tempDir.toString()));
        assertTrue(reloaded.getMessages("s2").isEmpty());
        assertFalse(Files.exists(file), "损坏文件应已改名备份，不再占用原路径");
        try (var stream = Files.list(file.getParent())) {
            assertTrue(stream.anyMatch(p -> p.getFileName().toString().contains(".corrupt-")),
                    "应留下 .corrupt- 备份供人工恢复");
        }
    }
}