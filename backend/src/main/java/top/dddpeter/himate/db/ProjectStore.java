package top.dddpeter.himate.db;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 项目（会话分组 + 工作目录）的 SQLite 存取。
 *
 * <p>项目 = 名称 + 可选工作目录 + 可选环境变量覆盖：
 * <ul>
 *   <li>目录在写入时校验存在且为目录，并归一化为真实绝对路径（展开 {@code ~}、解析符号链接）；
 *       项目目录自动进入 ShellSettings 的允许目录（读时推导，不在工具配置里落盘）；</li>
 *   <li>env 为该项目下会话执行 shell 命令时的环境变量覆盖（显式配置不过滤），JSON 存储 ≤4KB；</li>
 *   <li>删除项目不级联删会话：会话的 project_id 置空回落未分组（{@link SessionMetaStore#clearProject}）。</li>
 * </ul>
 */
@Component
public class ProjectStore {

    private static final Logger log = LoggerFactory.getLogger(ProjectStore.class);

    /** 项目名/目录等字段的长度钳制。 */
    public static final int MAX_NAME = 64;
    public static final int MAX_DIR = 512;
    /** env JSON 存储上限（对齐记忆模块的 KB 级钳制风格）。 */
    public static final int MAX_ENV_JSON = 4096;

    /** 单个项目定义（dir 已归一化；env 不可变）。 */
    public record Project(String id, String name, String dir, Map<String, String> env,
                          long createdAt, long updatedAt) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final SessionMetaStore sessions;

    public ProjectStore(JdbcTemplate appJdbcTemplate, ObjectMapper json, SessionMetaStore sessions) {
        this.jdbc = appJdbcTemplate;
        this.json = json;
        this.sessions = sessions;
    }

    // ==================== 查询 ====================

    /** 全部项目（按创建时间正序），附带会话数。 */
    public List<Map<String, Object>> listWithCount() {
        return jdbc.queryForList("""
                SELECT p.id, p.name, p.dir, p.env_json, p.created_at, p.updated_at,
                       (SELECT COUNT(*) FROM sessions s WHERE s.project_id = p.id) AS session_count
                FROM projects p ORDER BY p.created_at ASC, p.id ASC""");
    }

    /** 全部项目定义（按创建时间正序）。 */
    public List<Project> list() {
        return jdbc.queryForList("SELECT id, name, dir, env_json, created_at, updated_at FROM projects "
                + "ORDER BY created_at ASC, id ASC").stream().map(this::fromRow).toList();
    }

    public Project get(String id) {
        checkId(id);
        var rows = jdbc.queryForList(
                "SELECT id, name, dir, env_json, created_at, updated_at FROM projects WHERE id = ?", id);
        return rows.isEmpty() ? null : fromRow(rows.get(0));
    }

    /** 项目目录清单（仅磁盘上仍存在的），供 ShellSettings 合并允许目录。 */
    public List<Path> existingDirs() {
        List<Path> out = new java.util.ArrayList<>();
        for (Project p : list()) {
            if (p.dir() == null) {
                continue;
            }
            Path dir = Path.of(p.dir());
            if (Files.isDirectory(dir)) {
                out.add(dir);
            } else {
                log.debug("项目 {} 的目录已不存在，跳过允许目录合并: {}", p.name(), p.dir());
            }
        }
        return out;
    }

    /** 会话归属的项目（未分组或项目已删返回 null）。供工具层解析默认 cwd 与 env 覆盖。 */
    public Project projectOfSession(String sessionId) {
        String projectId = sessions.projectOfSession(sessionId);
        return projectId == null ? null : get(projectId);
    }

    // ==================== 写入 ====================

    /** 创建项目（dir 可空=纯分组；env 可空）。返回创建后的定义。 */
    public Project create(String name, String dir, Map<String, String> env) {
        String id = "p" + UUID.randomUUID().toString().replace("-", "");
        long now = System.currentTimeMillis();
        String normalizedDir = dir == null || dir.isBlank() ? null : validateDir(dir).toString();
        String envJson = serializeEnv(env);
        jdbc.update("INSERT INTO projects (id, name, dir, env_json, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                id, validateName(name), normalizedDir, envJson, now, now);
        log.info("项目已创建: {} (id={}, dir={})", name, id, normalizedDir);
        return get(id);
    }

    /** 整行更新（调用方基于 get() 修改后回写）。 */
    public void update(Project p) {
        checkId(p.id());
        jdbc.update("""
                UPDATE projects SET name = ?, dir = ?, env_json = ?, updated_at = ? WHERE id = ?""",
                validateName(p.name()),
                p.dir() == null || p.dir().isBlank() ? null : validateDir(p.dir()).toString(),
                serializeEnv(p.env()),
                System.currentTimeMillis(), p.id());
    }

    /** 删除项目并解除其下会话的归属（不删会话）。 */
    public void delete(String id) {
        checkId(id);
        jdbc.update("UPDATE sessions SET project_id = NULL WHERE project_id = ?", id);
        jdbc.update("DELETE FROM projects WHERE id = ?", id);
        log.info("项目已删除（会话回落未分组）: {}", id);
    }

    // ==================== 校验 ====================

    /** 名称校验：非空、≤64 字符。 */
    public static String validateName(String name) {
        String trimmed = name == null ? "" : name.strip();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("项目名称不能为空");
        }
        if (trimmed.length() > MAX_NAME) {
            throw new IllegalArgumentException("项目名称过长（≤" + MAX_NAME + " 字符）");
        }
        return trimmed;
    }

    /**
     * 目录校验：展开 {@code ~}，必须存在且为目录，返回解析符号链接后的真实绝对路径。
     * 写入时校验（目录可后补：先建纯分组项目，目录就绪后再绑定）。
     */
    public Path validateDir(String raw) {
        String trimmed = raw == null ? "" : raw.strip();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("工作目录不能为空");
        }
        if (trimmed.length() > MAX_DIR) {
            throw new IllegalArgumentException("目录路径过长");
        }
        String home = System.getProperty("user.home");
        String expanded = trimmed.equals("~") ? home
                : trimmed.startsWith("~/") || trimmed.startsWith("~\\") ? home + trimmed.substring(1) : trimmed;
        Path path = Path.of(expanded).toAbsolutePath().normalize();
        if (!Files.exists(path)) {
            throw new IllegalArgumentException("目录不存在：" + path);
        }
        if (!Files.isDirectory(path)) {
            throw new IllegalArgumentException("不是目录：" + path);
        }
        try {
            return path.toRealPath();
        } catch (Exception e) {
            return path;
        }
    }

    /** env 序列化为 JSON 并钳制大小；null/空 map 存 NULL。 */
    private String serializeEnv(Map<String, String> env) {
        if (env == null || env.isEmpty()) {
            return null;
        }
        Map<String, String> clean = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : env.entrySet()) {
            if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null) {
                clean.put(e.getKey().strip(), e.getValue());
            }
        }
        if (clean.isEmpty()) {
            return null;
        }
        try {
            String out = json.writeValueAsString(clean);
            if (out.length() > MAX_ENV_JSON) {
                throw new IllegalArgumentException("环境变量过大（JSON ≤ " + MAX_ENV_JSON + " 字符）");
            }
            return out;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("环境变量序列化失败：" + e.getMessage());
        }
    }

    /** 行 → Project（env JSON 解析失败按空 map 降级，不阻断列表）。 */
    private Project fromRow(Map<String, Object> row) {
        Map<String, String> env = new LinkedHashMap<>();
        Object envJson = row.get("env_json");
        if (envJson != null && !String.valueOf(envJson).isBlank()) {
            try {
                env = json.readValue(String.valueOf(envJson),
                        new TypeReference<Map<String, String>>() {
                        });
            } catch (Exception e) {
                log.warn("项目 env 解析失败，按空处理: {}", e.getMessage());
            }
        }
        Object dir = row.get("dir");
        return new Project(
                String.valueOf(row.get("id")),
                String.valueOf(row.get("name")),
                dir == null ? null : String.valueOf(dir),
                Map.copyOf(env),
                asLong(row.get("created_at")),
                asLong(row.get("updated_at")));
    }

    private static long asLong(Object raw) {
        return raw instanceof Number n ? n.longValue() : 0L;
    }

    private static void checkId(String id) {
        if (id == null || !SessionMetaStore.SAFE_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("非法的项目 id");
        }
    }
}
