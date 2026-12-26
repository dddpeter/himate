package top.dddpeter.himate.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.db.ProjectStore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 项目管理端点：项目 = 会话分组 + 工作目录（可多个）+ 可选环境变量覆盖。
 *
 * <ul>
 *   <li>GET /projects：项目清单（含会话数与目录清单）；</li>
 *   <li>POST /projects：创建 {@code {"name":"...", "dirs":["D:\\a","D:\\b"], "env":{"K":"V"}}}
 *       （dirs/env 可省略；dirs 逐个校验必须已存在，第一个为主目录）；兼容旧单目录字段
 *       {@code "dir":"..."}；</li>
 *   <li>PUT /projects/{id}：部分更新——body 缺省字段保持不变，显式 null 清除（dirs=null 回纯分组）；</li>
 *   <li>DELETE /projects/{id}：删除项目，其下会话 project_id 置空回落未分组（不删会话）。</li>
 * </ul>
 *
 * <p>项目目录自动进入本地命令/文件工具的允许目录（ShellSettings 读时推导），改删即生效；
 * 第一个目录是项目下会话的默认工作目录。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class ProjectController {

    private static final Logger log = LoggerFactory.getLogger(ProjectController.class);

    private final ProjectStore store;
    private final ObjectMapper json;

    public ProjectController(ProjectStore store, ObjectMapper json) {
        this.store = store;
        this.json = json;
    }

    /** 项目清单（活跃项目，含会话数）。 */
    @GetMapping("/projects")
    public Map<String, Object> list() {
        List<Map<String, Object>> projects = new ArrayList<>();
        for (Map<String, Object> row : store.listWithCount()) {
            List<String> dirs = parseDirsJson((String) row.get("dirs_json"));
            if (dirs.isEmpty() && row.get("dir") != null) {
                dirs = List.of(String.valueOf(row.get("dir")));
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.get("id"));
            item.put("name", row.get("name"));
            item.put("dirs", dirs);
            item.put("dir", dirs.isEmpty() ? null : dirs.get(0));
            item.put("env", parseEnvJson((String) row.get("env_json")));
            item.put("createdAt", row.get("created_at"));
            item.put("updatedAt", row.get("updated_at"));
            item.put("sessionCount", row.get("session_count"));
            Object archivedRaw = row.get("archived");
            item.put("archived", archivedRaw instanceof Boolean b ? b
                    : archivedRaw instanceof Number n && n.intValue() == 1);
            Object trustedRaw = row.get("trusted");
            item.put("trusted", trustedRaw instanceof Boolean b ? b
                    : !(trustedRaw instanceof Number n && n.intValue() == 0));
            projects.add(item);
        }
        return Map.of("ok", true, "projects", projects);
    }

    /** 已归档项目摘要（仅 id/name/会话数）：侧栏归档分组只露条目数，不露会话与目录。 */
    @GetMapping("/projects/archived")
    public Map<String, Object> archivedList() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : store.listArchivedWithCount()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.get("id"));
            item.put("name", row.get("name"));
            item.put("sessionCount", row.get("session_count"));
            items.add(item);
        }
        return Map.of("ok", true, "projects", items);
    }

    /** 创建项目。dirs/env 可省略；校验失败抛 IllegalArgumentException → 400。 */
    @PostMapping("/projects")
    public Map<String, Object> create(@RequestBody(required = false) Map<String, Object> body) {
        if (body == null || body.get("name") == null) {
            throw new IllegalArgumentException("缺少项目名称");
        }
        String name = String.valueOf(body.get("name"));
        List<String> dirs = dirsOf(body);
        ProjectStore.Project created = store.create(name, dirs, envOf(body.get("env")));
        log.info("REST 创建项目: {} ({})", created.name(), created.id());
        return Map.of("ok", true, "project", projectMap(created, 0));
    }

    /** 部分更新：body 缺省字段保持不变；dirs/env 显式 null 表示清除。 */
    @PutMapping("/projects/{id}")
    public Map<String, Object> update(@PathVariable String id,
                                      @RequestBody(required = false) Map<String, Object> body) {
        ProjectStore.Project current = store.get(id);
        if (current == null) {
            throw new IllegalArgumentException("项目不存在：" + id);
        }
        if (body == null) {
            throw new IllegalArgumentException("缺少更新内容");
        }
        ProjectStore.Project next = current;
        if (body.containsKey("name") && body.get("name") != null) {
            next = new ProjectStore.Project(next.id(), String.valueOf(body.get("name")),
                    next.dirs(), next.env(), next.createdAt(), next.updatedAt());
        }
        if (body.containsKey("dirs") || body.containsKey("dir")) {
            List<String> dirs = dirsOf(body);
            next = new ProjectStore.Project(next.id(), next.name(),
                    store.validateDirs(dirs), next.env(), next.createdAt(), next.updatedAt());
        }
        if (body.containsKey("env")) {
            Map<String, String> env = envOf(body.get("env"));
            next = new ProjectStore.Project(next.id(), next.name(), next.dirs(),
                    env == null || env.isEmpty() ? Map.of() : env,
                    next.createdAt(), next.updatedAt());
        }
        store.update(next);
        return Map.of("ok", true, "project", projectMap(store.get(id), 0));
    }

    /** 归档/恢复项目（归档不删，可恢复；其下会话入口随之隐藏）。 */
    @PutMapping("/projects/{id}/archived")
    public Map<String, Object> setArchived(@PathVariable String id, @RequestBody Map<String, Object> body) {
        ProjectStore.Project current = store.get(id);
        if (current == null) {
            throw new IllegalArgumentException("项目不存在：" + id);
        }
        boolean archived = body.get("archived") instanceof Boolean b && b
                || body.getOrDefault("archived", 0) instanceof Number n && n.intValue() == 1;
        store.setArchived(id, archived);
        return Map.of("ok", true, "message", archived
                ? "项目「" + current.name() + "」已归档（可随时恢复）"
                : "项目「" + current.name() + "」已恢复到项目列表");
    }

    /**
     * 信任门开关（ROADMAP 项 4）：收紧后约定文件（README 除外）/项目记忆/教训不再注入
     * system message，下一条消息起生效；README 降权为参考资料。
     */
    @PutMapping("/projects/{id}/trusted")
    public Map<String, Object> setTrusted(@PathVariable String id, @RequestBody Map<String, Object> body) {
        ProjectStore.Project current = store.get(id);
        if (current == null) {
            throw new IllegalArgumentException("项目不存在：" + id);
        }
        boolean trusted = body.get("trusted") instanceof Boolean b && b
                || body.getOrDefault("trusted", 0) instanceof Number n && n.intValue() == 1;
        store.setTrusted(id, trusted);
        return Map.of("ok", true, "message", trusted
                ? "项目「" + current.name() + "」已信任：约定文件、记忆与教训照常注入"
                : "项目「" + current.name() + "」已收紧：约定/记忆/教训不再注入（README 仅作参考），下一条消息起生效");
    }

    /** 删除项目；其下会话回落未分组。 */
    @DeleteMapping("/projects/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        ProjectStore.Project current = store.get(id);
        if (current == null) {
            throw new IllegalArgumentException("项目不存在：" + id);
        }
        store.delete(id);
        return Map.of("ok", true, "message", "项目「" + current.name() + "」已删除，其下会话已移至未分组");
    }

    /** body 的 dirs 数组（兼容旧 dir 单字符串）；字段缺省=null（保持不变语义由调用方判断）。 */
    @SuppressWarnings("unchecked")
    private static List<String> dirsOf(Map<String, Object> body) {
        Object raw = body.containsKey("dirs") ? body.get("dirs") : body.get("dir");
        if (raw == null) {
            return null;
        }
        if (raw instanceof List<?> list) {
            List<String> dirs = new ArrayList<>();
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    dirs.add(String.valueOf(item));
                }
            }
            return dirs;
        }
        String single = String.valueOf(raw);
        return single.isBlank() ? List.of() : List.of(single);
    }

    private static Map<String, String> envOf(Object raw) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("env 必须是字符串键值对象");
        }
        Map<String, String> env = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : map.entrySet()) {
            env.put(String.valueOf(e.getKey()), e.getValue() == null ? "" : String.valueOf(e.getValue()));
        }
        return env;
    }

    private Map<String, String> parseEnvJson(String envJson) {
        if (envJson == null || envJson.isBlank()) {
            return Map.of();
        }
        try {
            return json.readValue(envJson, new TypeReference<Map<String, String>>() {
            });
        } catch (Exception e) {
            return Map.of();
        }
    }

    private List<String> parseDirsJson(String dirsJson) {
        if (dirsJson == null || dirsJson.isBlank()) {
            return List.of();
        }
        try {
            List<String> dirs = json.readValue(dirsJson, new TypeReference<List<String>>() {
            });
            return dirs == null ? List.of() : dirs;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static Map<String, Object> projectMap(ProjectStore.Project p, long sessionCount) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", p.id());
        item.put("name", p.name());
        item.put("dirs", p.dirs());
        item.put("dir", p.primaryDir());
        item.put("env", p.env());
        item.put("createdAt", p.createdAt());
        item.put("updatedAt", p.updatedAt());
        item.put("sessionCount", sessionCount);
        return item;
    }
}
