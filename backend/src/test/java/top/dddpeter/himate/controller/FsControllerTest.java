package top.dddpeter.himate.controller;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FsController 单测：根列表、子目录列举（只列目录、排序、钳制）、非法路径拒绝。 */
class FsControllerTest {

    private final FsController controller = new FsController();

    @TempDir
    Path tempDir;

    @Test
    void 根模式返回盘符列表且无父级() {
        Map<String, Object> resp = controller.browse("");
        assertEquals(Boolean.TRUE, resp.get("ok"));
        assertEquals("", resp.get("path"));
        assertNull(resp.get("parent"));
        List<?> dirs = (List<?>) resp.get("dirs");
        assertNotNull(dirs);
        // Windows 至少有 C:\；*nix 有 /
        assertTrue(dirs.size() >= 1, "文件系统根至少一个: " + dirs);
    }

    @Test
    void 列举只含子目录且按名称排序() throws Exception {
        Files.createDirectories(tempDir.resolve("beta"));
        Files.createDirectories(tempDir.resolve("Alpha"));
        Files.createDirectories(tempDir.resolve("zeta").resolve("inner"));
        Files.writeString(tempDir.resolve("file.txt"), "x");

        Map<String, Object> resp = controller.browse(tempDir.toString());
        assertEquals(Boolean.TRUE, resp.get("ok"));
        assertEquals(tempDir.toRealPath().toString(), resp.get("path"));
        List<?> dirs = (List<?>) resp.get("dirs");
        assertEquals(3, dirs.size(), "只列目录不含文件");
        assertEquals("Alpha", ((Map<?, ?>) dirs.get(0)).get("name"), "按名称不区分大小写排序");
        assertNotNull(resp.get("parent"), "非根目录带父级");
    }

    @Test
    void 非法路径拒绝() throws Exception {
        assertThrows(IllegalArgumentException.class,
                () -> controller.browse(tempDir.resolve("ghost").toString()), "不存在");
        Path file = Files.writeString(tempDir.resolve("f.txt"), "x");
        assertThrows(IllegalArgumentException.class,
                () -> controller.browse(file.toString()), "是文件不是目录");
    }

    @Test
    void 条目超限被钳制() throws Exception {
        for (int i = 0; i < FsController.MAX_ENTRIES + 5; i++) {
            Files.createDirectories(tempDir.resolve("d" + String.format("%03d", i)));
        }
        Map<String, Object> resp = controller.browse(tempDir.toString());
        assertEquals(FsController.MAX_ENTRIES, ((List<?>) resp.get("dirs")).size(), "响应钳制到上限");
    }
}
