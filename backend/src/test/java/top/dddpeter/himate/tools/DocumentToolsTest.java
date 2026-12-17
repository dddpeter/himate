package top.dddpeter.himate.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.dddpeter.himate.db.ProjectStore;
import top.dddpeter.himate.db.SessionMetaStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * {@link DocumentTools} 的路径边界回归：
 * 相对路径仍锁存储根（防穿越/防符号链接逃逸）；
 * 绝对路径放行存储根内部与允许目录白名单，白名单外拒绝。
 */
class DocumentToolsTest {

    @TempDir
    Path root;

    @TempDir
    Path allowed;

    /** 显式白名单构造（非空时 setDirs 落库；空则用默认目录，仅用于走存储根口径的用例）。 */
    private DocumentTools tools(List<Path> allowDirs) {
        StoragePathService sps = new StoragePathService(mock(SessionMetaStore.class), root.toString());
        ShellProperties props = new ShellProperties();
        props.setAllowed(true);
        ShellSettings settings = new ShellSettings(
                mock(SessionMetaStore.class), mock(ProjectStore.class), props, sps);
        if (!allowDirs.isEmpty()) {
            settings.setDirs(allowDirs.stream().map(Path::toString).toList());
        }
        return new DocumentTools(new FileStorageService(sps), settings);
    }

    @Test
    void rejectsParentTraversal() throws Exception {
        Path outside = root.resolveSibling("outside-secret.txt");
        Files.writeString(outside, "TOP_SECRET", StandardCharsets.UTF_8);
        try {
            String result = tools(List.of()).parseDocument("../outside-secret.txt", "text");
            assertEquals("文件路径不合法", result);
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void readsFileInsideRoot() throws Exception {
        Files.writeString(root.resolve("inside.txt"), "hello", StandardCharsets.UTF_8);
        assertTrue(tools(List.of()).parseDocument("inside.txt", "text").contains("hello"));
    }

    @Test
    void rejectsSymlinkEscapeInsideRoot() throws Exception {
        Path outside = root.resolveSibling("outside-secret-secret.txt");
        Files.writeString(outside, "TOP_SECRET", StandardCharsets.UTF_8);
        Files.createSymbolicLink(root.resolve("link.txt"), outside);
        try {
            assertEquals("文件路径不合法", tools(List.of()).parseDocument("link.txt", "text"));
        } finally {
            Files.deleteIfExists(root.resolve("link.txt"));
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void rejectsAbsoluteOutsideWhitelist() throws Exception {
        Path outside = root.resolveSibling("outside-secret.txt");
        Files.writeString(outside, "TOP_SECRET", StandardCharsets.UTF_8);
        try {
            String result = tools(List.of(root)).parseDocument(outside.toString(), "text");
            assertTrue(result.startsWith("路径不在允许范围内"), result);
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void readsAbsoluteInsideRoot() throws Exception {
        // 兼容旧行为：存储根内的绝对路径直接放行（文档问答链路的既有调用口径）
        Files.writeString(root.resolve("inside.txt"), "hello", StandardCharsets.UTF_8);
        String abs = root.resolve("inside.txt").toString();
        assertTrue(tools(List.of()).parseDocument(abs, "text").contains("hello"));
    }

    @Test
    void readsAbsoluteInWhitelistedDir() throws Exception {
        Files.writeString(allowed.resolve("exam.txt"), "ASSESSMENT", StandardCharsets.UTF_8);
        String abs = allowed.resolve("exam.txt").toString();
        assertTrue(tools(List.of(allowed)).parseDocument(abs, "text").contains("ASSESSMENT"));
    }
}
