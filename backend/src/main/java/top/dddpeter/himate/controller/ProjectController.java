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
 * 项目管理端点：项目 = 会话分组 + 可选工作目录 + 可选环境变量覆盖。
 *
 * <ul>
 *   <li>GET /projects：项目清单（含会话数）；</li>
 *   <li>POST /projects：创建 {@code {"name":"...", "dir":"D:\\work\\demo", "env":{"K":"V"}}}
 *       （dir/env 可省略；dir 必须已存在，写前校验）；</li>
 *   <li>PUT /projects/{id}：部分更新——body 缺省字段保持不变，显式 null 清除（dir=null 回纯分组）；</li>
 *   <li>DELETE /projects/{id}：删除项目，其下会话 project_id 置空回落未分组（不删会话）。</li>
 * </ul>
 *
 * <p>项目目录自动进入本地命令/文件工具的允许目录（ShellSettings 读时推导），改删即生效。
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

    /** 项目清单（含会话数）。 */
    @GetMapping("/projects")
    public Map<String, Object> list() {
        List<Map<String, Object>> projects = new ArrayList<>();
        for (Map<String, Object> row : store.listWithCount()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.get("id"));
            item.put("name", row.get("name"));
            item.put("dir", row.get("dir"));
            item.put("env", parseEnvJson((String) row.get("env_json")));
            item.put("createdAt", row.get("created_at"));
            item.put("updatedAt", row.get("updated_at"));
            item.put("sessionCount", row.get("session_count"));
            projects.add(item);
        }
        return Map.of("ok", true, "projects", projects);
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

    /** 创建项目。dir/env 可省略；校验失败抛 IllegalArgumentException → 400。 */
    @PostMapping("/projects")
    public Map<String, Object> create(@RequestBody(required = false) Map<String, Object> body) {
        if (body == null || body.get("name") == null) {
            throw new IllegalArgumentException("缺少项目名称");
        }
        String name = String.valueOf(body.get("name"));
        String dir = body.get("dir") == null ? null : String.valueOf(body.get("dir"));
        ProjectStore.Project created = store.create(name, dir, envOf(body.get("env")));
        log.info("REST 创建项目: {} ({})", created.name(), created.id());
        return Map.of("ok", true, "project", projectMap(created, 0));
    }

    /** 部分更新：body 缺省字段保持不变；dir/env 显式 null 表示清除。 */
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
                    next.dir(), next.env(), next.createdAt(), next.updatedAt());
        }
        if (body.containsKey("dir")) {
            String dir = body.get("dir") == null ? null : String.valueOf(body.get("dir"));
            String normalized = dir == null || dir.isBlank() ? null
                    : store.validateDir(dir).toString();
            next = new ProjectStore.Project(next.id(), next.name(), normalized,
                    next.env(), next.createdAt(), next.updatedAt());
        }
        if (body.containsKey("env")) {
            Map<String, String> env = envOf(body.get("env"));
            next = new ProjectStore.Project(next.id(), next.name(), next.dir(),
                    env == null || env.isEmpty() ? Map.of() : env,
                    next.createdAt(), next.updatedAt());
        }
        store.update(next);
        return Map.of("ok", true, "project", projectMap(store.get(id), 0));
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

    private static Map<String, Object> projectMap(ProjectStore.Project p, long sessionCount) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", p.id());
        item.put("name", p.name());
        item.put("dir", p.dir());
        item.put("env", p.env());
        item.put("createdAt", p.createdAt());
        item.put("updatedAt", p.updatedAt());
        item.put("sessionCount", sessionCount);
        return item;
    }
}
