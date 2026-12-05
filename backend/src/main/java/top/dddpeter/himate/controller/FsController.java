package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文件系统目录浏览（仅服务「项目目录选择器」弹窗）。
 *
 * <p>{@code GET /fs/dirs?path=}——path 为空返回文件系统根（Windows 盘符列表），否则返回该目录的
 * 直接子目录清单（不含文件，按名称排序）。只列目录不做任何写操作。
 *
 * <p>安全边界：{@code LocalOnlyFilter} 把 /api 限制在回环来源（非本机直接 403），CORS 白名单
 * 令外部页面读不到响应；这是给**人**用的选择器，不注册为 LLM 工具。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class FsController {

    private static final Logger log = LoggerFactory.getLogger(FsController.class);

    /** 单层目录条目上限（系统目录如 C:\Windows\System32 子目录极多，钳制防爆响应）。 */
    static final int MAX_ENTRIES = 500;

    /** 浏览目录：path 为空 → 文件系统根；否则 → 该目录的直接子目录。 */
    @GetMapping("/fs/dirs")
    public Map<String, Object> browse(@RequestParam(value = "path", required = false) String raw) {
        String trimmed = raw == null ? "" : raw.strip();
        if (trimmed.isEmpty()) {
            return rootsResponse();
        }
        Path dir = Path.of(trimmed).toAbsolutePath().normalize();
        if (!Files.exists(dir)) {
            throw new IllegalArgumentException("路径不存在：" + dir);
        }
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("不是目录：" + dir);
        }
        List<Map<String, Object>> listed = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            stream.filter(Files::isDirectory)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase()))
                    .limit(MAX_ENTRIES + 1L)
                    .forEach(p -> listed.add(dirEntry(p)));
        } catch (IOException e) {
            throw new IllegalArgumentException("无法读取目录：" + dir + "（" + e.getMessage() + "）");
        }
        List<Map<String, Object>> dirs = listed.size() > MAX_ENTRIES
                ? new ArrayList<>(listed.subList(0, MAX_ENTRIES)) : listed;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("path", dir.toString());
        m.put("parent", dir.getParent() == null ? null : dir.getParent().toString());
        m.put("dirs", dirs);
        return m;
    }

    /** 文件系统根（Windows 盘符 / *nix 的 /）。 */
    private static Map<String, Object> rootsResponse() {
        List<Map<String, Object>> dirs = new ArrayList<>();
        for (Path root : java.nio.file.FileSystems.getDefault().getRootDirectories()) {
            if (Files.isDirectory(root)) {
                dirs.add(dirEntry(root));
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("path", "");
        m.put("parent", null);
        m.put("dirs", dirs);
        return m;
    }

    private static Map<String, Object> dirEntry(Path p) {
        Map<String, Object> item = new LinkedHashMap<>();
        String path = p.toString();
        Object name = p.getFileName();
        item.put("name", name == null ? path : name.toString());
        item.put("path", path);
        return item;
    }
}
