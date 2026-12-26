package top.dddpeter.himate.db;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 项目（会话分组 + 工作目录）的 SQLite 存取。
 *
 * <p>项目 = 名称 + 若干工作目录（0..n）+ 可选环境变量覆盖：
 * <ul>
 *   <li>目录在写入时逐个校验存在且为目录，并归一化为真实绝对路径（展开 {@code ~}、解析符号链接）；
 *       所有项目目录自动进入 ShellSettings 的允许目录（读时推导，不在工具配置里落盘）；
 *       第一个目录为**主目录**（项目下会话的默认工作目录）；</li>
 *   <li>存储：{@code dirs_json}（JSON 数组）为准；旧列 {@code dir} 同步写主目录做兼容
 *       （旧实例/旧读取方不至于读到过期值），读取时 dirs_json 缺失则回退旧列；</li>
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
    /** 单项目目录数上限（防误操作拖爆配置）。 */
    public static final int MAX_DIRS = 20;
    /** env JSON 存储上限（对齐记忆模块的 KB 级钳制风格）。 */
    public static final int MAX_ENV_JSON = 4096;
    /** dirs JSON 存储上限。 */
    public static final int MAX_DIRS_JSON = 16 * 1024;

    /** 单个项目定义（dirs 已归一化去重，第一个为主目录；env 不可变）。 */
    public record Project(String id, String name, List<String> dirs, Map<String, String> env,
                          long createdAt, long updatedAt) {

        /** 主目录（默认工作目录；纯分组项目为 null）。 */
        public String primaryDir() {
            return dirs.isEmpty() ? null : dirs.get(0);
        }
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

    private static final String SELECT_COLUMNS =
            "id, name, dir, dirs_json, env_json, created_at, updated_at";

    /** 全部活跃项目（按创建时间正序），附带会话数。 */
    public List<Map<String, Object>> listWithCount() {
        return jdbc.queryForList("""
                SELECT p.id, p.name, p.dir, p.dirs_json, p.env_json, p.created_at, p.updated_at, p.archived, p.trusted,
                       (SELECT COUNT(*) FROM sessions s WHERE s.project_id = p.id) AS session_count
                FROM projects p WHERE p.archived = 0 ORDER BY p.created_at ASC, p.id ASC""");
    }

    /** 已归档项目摘要（仅 id/name/会话数）：侧栏归档分组只露条目数，不露会话与目录。 */
    public List<Map<String, Object>> listArchivedWithCount() {
        return jdbc.queryForList("""
                SELECT p.id, p.name,
                       (SELECT COUNT(*) FROM sessions s WHERE s.project_id = p.id) AS session_count
                FROM projects p WHERE p.archived = 1 ORDER BY p.updated_at DESC, p.id ASC""");
    }

    /** 全部项目定义（按创建时间正序）。 */
    public List<Project> list() {
        return jdbc.queryForList("SELECT " + SELECT_COLUMNS + " FROM projects "
                + "ORDER BY created_at ASC, id ASC").stream().map(this::fromRow).toList();
    }

    public Project get(String id) {
        checkId(id);
        var rows = jdbc.queryForList(
                "SELECT " + SELECT_COLUMNS + " FROM projects WHERE id = ?", id);
        return rows.isEmpty() ? null : fromRow(rows.get(0));
    }

    /** 项目目录清单（仅磁盘上仍存在的），供 ShellSettings 合并允许目录。 */
    public List<Path> existingDirs() {
        List<Path> out = new ArrayList<>();
        for (Project p : list()) {
            for (String dir : p.dirs()) {
                Path path = Path.of(dir);
                if (Files.isDirectory(path)) {
                    out.add(path);
                } else {
                    log.debug("项目 {} 的目录已不存在，跳过允许目录合并: {}", p.name(), dir);
                }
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

    /** 创建项目（dirs 可空=纯分组；env 可空）。返回创建后的定义。 */
    public Project create(String name, List<String> dirs, Map<String, String> env) {
        String id = "p" + UUID.randomUUID().toString().replace("-", "");
        long now = System.currentTimeMillis();
        List<String> normalized = validateDirs(dirs);
        String envJson = serializeEnv(env);
        jdbc.update("""
                INSERT INTO projects (id, name, dir, dirs_json, env_json, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)""",
                id, validateName(name), primaryOrNull(normalized), serializeDirs(normalized),
                envJson, now, now);
        log.info("项目已创建: {} (id={}, dirs={})", name, id, normalized);
        return get(id);
    }

    /** 整行更新（调用方基于 get() 修改后回写）。 */
    public void update(Project p) {
        checkId(p.id());
        List<String> normalized = validateDirs(p.dirs());
        jdbc.update("""
                UPDATE projects SET name = ?, dir = ?, dirs_json = ?, env_json = ?, updated_at = ?
                WHERE id = ?""",
                validateName(p.name()), primaryOrNull(normalized), serializeDirs(normalized),
                serializeEnv(p.env()), System.currentTimeMillis(), p.id());
    }

    /** 删除项目并解除其下会话的归属（不删会话）。 */
    public void delete(String id) {
        checkId(id);
        jdbc.update("UPDATE sessions SET project_id = NULL WHERE project_id = ?", id);
        jdbc.update("DELETE FROM projects WHERE id = ?", id);
        log.info("项目已删除（会话回落未分组）: {}", id);
    }

    /** 归档/恢复项目（归档不解除会话归属；会话列表里项目下的会话随之隐藏入口，可整体恢复）。 */
    public void setArchived(String id, boolean archived) {
        checkId(id);
        jdbc.update("UPDATE projects SET archived = ?, updated_at = ? WHERE id = ?",
                archived ? 1 : 0, System.currentTimeMillis(), id);
        log.info("项目已{}: {}", archived ? "归档" : "恢复", id);
    }

    /** 仓库是否受信任（列缺失等异常按信任处理——不因读失败把项目约定静默丢掉）。 */
    public boolean isTrusted(String id) {
        checkId(id);
        try {
            Integer v = jdbc.queryForObject("SELECT trusted FROM projects WHERE id = ?", Integer.class, id);
            return v == null || v == 1;
        } catch (Exception e) {
            log.warn("读取项目信任标志失败（按信任处理）: id={} {}", id, e.getMessage());
            return true;
        }
    }

    /** 信任/收紧项目（信任门：0 时 ProjectDocsReader 跳过约定/记忆/教训注入，只注 README 降权）。 */
    public void setTrusted(String id, boolean trusted) {
        checkId(id);
        jdbc.update("UPDATE projects SET trusted = ?, updated_at = ? WHERE id = ?",
                trusted ? 1 : 0, System.currentTimeMillis(), id);
        log.info("项目信任门已{}: {}", trusted ? "开启" : "收紧", id);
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
     * 目录清单校验：逐个展开 {@code ~}、必须存在且为目录，归一化为真实绝对路径并去重（保持顺序）。
     * null/空清单 = 纯分组项目。
     */
    public List<String> validateDirs(List<String> rawDirs) {
        if (rawDirs == null || rawDirs.isEmpty()) {
            return List.of();
        }
        if (rawDirs.size() > MAX_DIRS) {
            throw new IllegalArgumentException("目录数量过多（≤" + MAX_DIRS + " 个）");
        }
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String raw : rawDirs) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            set.add(validateDir(raw).toString());
        }
        return List.copyOf(set);
    }

    /**
     * 单个目录校验：展开 {@code ~}，必须存在且为目录，返回解析符号链接后的真实绝对路径。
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

    // ==================== 序列化 ====================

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

    /** dirs 序列化为 JSON 数组；空清单存 NULL。 */
    private String serializeDirs(List<String> dirs) {
        if (dirs == null || dirs.isEmpty()) {
            return null;
        }
        try {
            String out = json.writeValueAsString(dirs);
            if (out.length() > MAX_DIRS_JSON) {
                throw new IllegalArgumentException("目录清单过大（JSON ≤ " + MAX_DIRS_JSON + " 字符）");
            }
            return out;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("目录清单序列化失败：" + e.getMessage());
        }
    }

    /** 行 → Project（dirs_json 为准，缺失回退旧 dir 列；解析失败降级不阻断列表）。 */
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
        List<String> dirs = new ArrayList<>();
        Object dirsJson = row.get("dirs_json");
        if (dirsJson != null && !String.valueOf(dirsJson).isBlank()) {
            try {
                List<String> parsed = json.readValue(String.valueOf(dirsJson),
                        new TypeReference<List<String>>() {
                        });
                if (parsed != null) {
                    parsed.stream().filter(d -> d != null && !d.isBlank()).forEach(dirs::add);
                }
            } catch (Exception e) {
                log.warn("项目 dirs 解析失败，回退旧 dir 列: {}", e.getMessage());
            }
        }
        if (dirs.isEmpty()) {
            Object dir = row.get("dir");
            if (dir != null && !String.valueOf(dir).isBlank()) {
                dirs.add(String.valueOf(dir));
            }
        }
        return new Project(
                String.valueOf(row.get("id")),
                String.valueOf(row.get("name")),
                List.copyOf(dirs),
                Map.copyOf(env),
                asLong(row.get("created_at")),
                asLong(row.get("updated_at")));
    }

    /** 旧 dir 列兼容写：主目录或 NULL。 */
    private static String primaryOrNull(List<String> dirs) {
        return dirs.isEmpty() ? null : dirs.get(0);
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
