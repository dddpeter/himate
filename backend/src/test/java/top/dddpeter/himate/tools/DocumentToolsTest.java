package top.dddpeter.himate.tools;

import static org.mockito.Mockito.mock;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.tools.StoragePathService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DocumentTools} 的路径边界回归：存储根目录之外的文件不能被解析。
 */
class DocumentToolsTest {

    @TempDir
    Path root;

    @Test
    void rejectsParentTraversal() throws Exception {
        Path outside = root.resolveSibling("outside-secret.txt");
        Files.writeString(outside, "TOP_SECRET", StandardCharsets.UTF_8);
        try {
            DocumentTools tools = new DocumentTools(new FileStorageService(new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), root.toString())));
            String result = tools.parseDocument("../outside-secret.txt", "text");
            assertEquals("文件路径不合法", result);
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void readsFileInsideRoot() throws Exception {
        Files.writeString(root.resolve("inside.txt"), "hello", StandardCharsets.UTF_8);
        DocumentTools tools = new DocumentTools(new FileStorageService(new top.dddpeter.himate.tools.StoragePathService(org.mockito.Mockito.mock(top.dddpeter.himate.db.SessionMetaStore.class), root.toString())));
        String result = tools.parseDocument("inside.txt", "text");
        assertTrue(result.contains("hello"));
    }
}