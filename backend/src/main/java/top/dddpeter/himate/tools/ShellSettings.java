package top.dddpeter.himate.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.ProjectStore;
import top.dddpeter.himate.db.SessionMetaStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 本地命令设置：总闸、运行模式、允许的工作目录，全部存 SQLite {@code app_config}。
 *
 * <p>yml（{@code agent.shell.*}）只作为**首次默认值**；一旦管理界面写过就以库里的为准。
 * 所有读取都取当前值，因此开关/目录改动下一轮对话即生效，无需重启。
 *
 * <p>目录约束语义：模型指定的 {@code cwd} 必须落在允许目录（含子目录）内；
 * 未指定时用默认工作目录（{@code agent.shell.cwd} → {@code storage.local-path} → 用户目录），
 * 默认目录在初始化时自动并入允许列表。注意这是**工作目录**约束，不是文件系统沙箱——
 * 命令自身仍可访问其他路径，破坏性命令由 {@code ShellGuard} 黑名单拦截。
 *
 * <p>允许目录 = 用户配置（{@code tools.shell.dirs}）∪ 项目工作目录（{@link ProjectStore}
 * 读时推导，**不落盘**到工具配置——项目改删自动生效）。会话归属项目时，默认工作目录
 * 优先取项目目录（{@code resolveCwd(raw, sessionId)} / {@code defaultCwd(sessionId)}）。
 */
@Component
public class ShellSettings {

    private static final Logger log = LoggerFactory.getLogger(ShellSettings.class);

    public static final String KEY_ENABLED = "tools.shell.enabled";
    public static final String KEY_MODE = "tools.shell.mode";
    public static final String KEY_DIRS = "tools.shell.dirs";
    public static final String KEY_SHELL = "tools.shell.shell";
    /** 单次执行上限秒（db 键；空 = 用 yml 的 agent.shell.max-timeout-seconds 兜底）。 */
    public static final String KEY_MAX_TIMEOUT_SECONDS = "tools.shell.max-timeout-seconds";
    /** 上限下限（秒）：低于 1s 无意义，且会让「超时」与「立即失败」混淆。 */
    public static final int MIN_MAX_TIMEOUT_SECONDS = 1;
    /** 上限上限（秒）：1 小时——再长就改用后台命令轮询，别把回合焊死。 */
    public static final int MAX_MAX_TIMEOUT_SECONDS = 3600;

    /** 运行模式：off（一律拒绝）/ auto（过判定层即执行）；模式层已下线 confirm 模式，判定层确认链路仍在。 */
    public static final Set<String> MODES = Set.of("off", "auto");
    public static final String DEFAULT_MODE = "auto";
    /** Windows shell 选择：auto 探测（bash→PowerShell→cmd）/ 关键字直选 / 自定义可执行文件路径。 */
    public static final Set<String> SHELLS = Set.of("auto", "bash", "powershell", "cmd");
    public static final String DEFAULT_SHELL = "auto";

    private final SessionMetaStore store;
    private final ProjectStore projectStore;
    private final ObjectMapper json = new ObjectMapper();
    private final StoragePathService storagePaths;
    /** 用户显式配置的 agent.shell.cwd（非空时优先于存储根，定型）；空 = 跟随存储根动态取。 */
    private final Path explicitDefaultCwd;
    private final Path userHomeDir;
    /** 用户是否显式设置过允许目录（KEY_DIRS 落库=显式收紧）：收紧后不再自动并入存储根。 */
    private final boolean dirsExplicit;

    private volatile boolean enabled;
    private volatile String mode;
    private volatile List<Path> dirs;
    private volatile String shell;
    /** 单次执行上限秒（运行时可配，db 优先；yml 只作首次默认值）。 */
    private volatile int maxTimeoutSeconds;

    public ShellSettings(SessionMetaStore store, ProjectStore projectStore,
                         ShellProperties properties, StoragePathService storagePaths) {
        this.store = store;
        this.projectStore = projectStore;
        this.storagePaths = storagePaths;
        this.enabled = Boolean.parseBoolean(readStored(KEY_ENABLED, String.valueOf(properties.isAllowed())));
        this.mode = normalizeMode(readStored(KEY_MODE, properties.getMode()));
        this.shell = normalizeShell(readStored(KEY_SHELL, properties.getShell()));
        // 单次执行上限：db 优先（运行时可调），yml 只作首次默认值。
        // 上限要能超过外层工具预算，否则「内层给 300s、外层 120s 先掐断」的老问题照旧。
        this.maxTimeoutSeconds = clampMaxTimeoutSeconds(
                readStored(KEY_MAX_TIMEOUT_SECONDS, String.valueOf(properties.getMaxTimeoutSeconds())));
        // 显式配置的 agent.shell.cwd 定型（用户明确指定，不随存储根热切漂移）；
        // 未配置时 defaultCwd() 动态读存储根（热切跟随，2026-12-11）
        Path resolved = resolveExplicitDefaultCwd(properties);
        this.explicitDefaultCwd = resolved;
        this.userHomeDir = realPath(Path.of(System.getProperty("user.home")));
        this.dirsExplicit = readStored(KEY_DIRS, null) != null;
        this.dirs = loadDirs(properties);
        log.info("本地命令设置: enabled={} mode={} dirs={} cwd={}",
                enabled, mode, dirs, defaultCwd());
    }

    // ==================== 总闸 ====================

    /** 总闸：关闭时工具对模型不可见（工具内部也会再拦一次）。 */
    public boolean enabled() {
        return enabled;
    }

    /** 开关总闸并持久化。 */
    public boolean setEnabled(boolean next) {
        this.enabled = next;
        persist(KEY_ENABLED, String.valueOf(next));
        log.info("本地命令总闸切换为: {}", next);
        return next;
    }

    // ==================== Windows shell 选择 ====================

    /**
     * 当前 shell 配置：auto / bash / powershell / cmd / 自定义可执行文件路径。
     * 仅对 Windows 生效（其他平台恒用 sh）；auto 按 bash→PowerShell→cmd 探测。
     */
    public String shell() {
        return shell;
    }

    /**
     * 修改 shell 并持久化，下一轮命令即生效（无需重启）。
     *
     * @throws IllegalArgumentException 空值、未知关键字，或自定义路径不存在/非文件
     */
    public String setShell(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("shell 配置不能为空（可选 auto/bash/powershell/cmd 或可执行文件路径）");
        }
        String v = raw.trim();
        String keyword = SHELLS.stream().filter(v::equalsIgnoreCase).findFirst().orElse(null);
        String next;
        if (keyword != null) {
            next = keyword;
        } else {
            Path target = expand(v);
            if (!Files.exists(target) || !Files.isRegularFile(target)) {
                throw new IllegalArgumentException("非法 shell：" + v
                        + "（可选 auto/bash/powershell/cmd，或指向可执行文件的完整路径）");
            }
            next = target.toString();
        }
        this.shell = next;
        persist(KEY_SHELL, next);
        log.info("本地命令 shell 切换为: {}", next);
        return next;
    }

    // ==================== 运行模式 ====================

    /**
     * 单次执行上限秒（有效值）：db 优先，yml 兜底。
     *
     * <p>这是内层预算。外层 {@code ToolTimeoutExecutor} 的预算必须 ≥ 本值，
     * 否则外层先把调用掐断、内层预算形同虚设（进程还会成孤儿继续跑）。
     */
    public int maxTimeoutSeconds() {
        return maxTimeoutSeconds;
    }

    /**
     * 修改单次执行上限并持久化，下一轮命令即生效（无需重启）。
     *
     * @throws IllegalArgumentException 超出 {@value #MIN_MAX_TIMEOUT_SECONDS}~{@value #MAX_MAX_TIMEOUT_SECONDS} 秒
     */
    public int setMaxTimeoutSeconds(int next) {
        if (next < MIN_MAX_TIMEOUT_SECONDS || next > MAX_MAX_TIMEOUT_SECONDS) {
            throw new IllegalArgumentException("单次执行上限须为 "
                    + MIN_MAX_TIMEOUT_SECONDS + "~" + MAX_MAX_TIMEOUT_SECONDS + " 秒的整数");
        }
        this.maxTimeoutSeconds = next;
        persist(KEY_MAX_TIMEOUT_SECONDS, String.valueOf(next));
        log.info("本地命令单次执行上限切换为: {}s", next);
        return next;
    }

    /** 上限钳制：非法值回落到 yml 默认（不因手改库把执行上限变成 0 或天文数字）。 */
    private static int clampMaxTimeoutSeconds(String raw) {
        try {
            int v = Integer.parseInt(raw.trim());
            if (v >= MIN_MAX_TIMEOUT_SECONDS && v <= MAX_MAX_TIMEOUT_SECONDS) {
                return v;
            }
        } catch (NumberFormatException e) {
            // 落库值非法 → 用默认值
        }
        return 120;
    }

    public String mode() {
        return mode;
    }

    /** 修改模式并持久化；非法值抛 IllegalArgumentException。 */
    public String setMode(String next) {
        String normalized = normalizeMode(next);
        if (!MODES.contains(normalized)) {
            throw new IllegalArgumentException("非法模式：" + next + "（可选 off/auto）");
        }
        this.mode = normalized;
        persist(KEY_MODE, normalized);
        log.info("本地命令模式切换为: {}", normalized);
        return normalized;
    }

    // ==================== 允许目录 ====================

    /** 用户配置的允许目录（已归一化的绝对路径，按用户顺序；不含项目目录）。 */
    public List<Path> dirs() {
        return dirs;
    }

    /**
     * 有效允许目录 = 用户配置 ∪ 项目工作目录（读时推导，项目目录不存在时跳过）；
     * 用户<b>未显式收紧</b>允许目录时（首次初始化口径），自动并入当前存储根（动态，
     * 2026-12-11 热切：切根后 Shell/File 工具对新目录放行）。用户显式收紧（setDirs
     * 落库）后不再自动并入——尊重「移除默认目录 = 拒绝默认 cwd」的既有收紧语义。
     * 威胁模型不变：自动并入的目录来自用户设置页的显式配置，ShellGuard 命令黑名单
     * 不因此放宽。
     */
    public List<Path> effectiveDirs() {
        LinkedHashSet<Path> merged = new LinkedHashSet<>(dirs);
        try {
            merged.addAll(projectStore.existingDirs());
        } catch (Exception e) {
            log.warn("项目目录并入允许目录失败（按用户配置放行）: {}", e.getMessage());
        }
        if (!dirsExplicit) {
            try {
                merged.add(realPath(storagePaths.root()));
            } catch (Exception e) {
                log.warn("存储根并入允许目录失败（跳过）: {}", e.getMessage());
            }
        }
        return List.copyOf(merged);
    }

    /** 默认工作目录（未指定 cwd 时使用，不区分会话）：显式配置优先，否则跟随存储根动态取。 */
    public Path defaultCwd() {
        if (explicitDefaultCwd != null) {
            return explicitDefaultCwd;
        }
        Path root = storagePaths.root();
        try {
            return realPath(root);
        } catch (Exception e) {
            return root;
        }
    }

    /**
     * 会话感知默认工作目录：会话归属项目且项目目录仍存在时用项目目录，否则全局默认。
     */
    public Path defaultCwd(String sessionId) {
        Path projectDir = projectDirOf(sessionId);
        return projectDir != null ? projectDir : defaultCwd();
    }

    /** 会话所属项目的主目录；未归属项目/目录已消失返回 null（与 defaultCwd 的回落语义区别）。 */
    public Path projectDirOfSession(String sessionId) {
        return projectDirOf(sessionId);
    }

    /**
     * 替换允许目录列表（整体覆盖）。
     *
     * @param raw 用户输入的路径（支持 {@code ~} 前缀），至少一项
     * @return 归一化后可展示的目录列表
     * @throws IllegalArgumentException 路径为空/不存在/非目录/列表为空
     */
    public List<String> setDirs(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            throw new IllegalArgumentException("至少保留一个允许目录");
        }
        List<Path> resolved = resolveDirs(raw);
        if (resolved.isEmpty()) {
            throw new IllegalArgumentException("至少保留一个允许目录");
        }
        this.dirs = List.copyOf(resolved);
        persistDirs();
        log.info("本地命令允许目录更新为: {}", resolved);
        return resolved.stream().map(Path::toString).toList();
    }

    /** 新增一个允许目录（已存在则幂等）。 */
    public List<String> addDir(String raw) {
        List<String> next = new ArrayList<>(dirs.stream().map(Path::toString).toList());
        next.add(raw);
        return setDirs(next);
    }

    /**
     * 校验模型指定的工作目录（不区分会话，默认目录用全局默认）。
     *
     * @param raw 相对/绝对路径或 null（null → 默认工作目录）
     * @return 可直接交给 ProcessBuilder 的目录
     * @throws IllegalArgumentException 目录不存在、不是目录、或不在允许列表内
     */
    public Path resolveCwd(String raw) {
        return resolveCwd(raw, null);
    }

    /**
     * 校验模型指定的工作目录（会话感知）：raw 为空时默认取会话所属项目的目录（存在时），
     * 否则全局默认目录。
     */
    public Path resolveCwd(String raw, String sessionId) {
        Path target = (raw == null || raw.isBlank()) ? defaultCwd(sessionId) : expand(raw);
        if (!Files.exists(target)) {
            throw new IllegalArgumentException("工作目录不存在：" + target);
        }
        if (!Files.isDirectory(target)) {
            throw new IllegalArgumentException("不是目录：" + target);
        }
        Path real = realPath(target);
        for (Path dir : effectiveDirs()) {
            if (isUnder(real, dir)) {
                return real;
            }
        }
        throw new IllegalArgumentException("工作目录不在允许范围内：" + real
                + "（可在 设置 → 本地工具 中添加允许目录）");
    }

    /** 判断某路径是否落在有效允许目录内（用户配置 ∪ 项目目录）。 */
    public boolean isAllowed(Path target) {
        Path real = realPath(target);
        for (Path dir : effectiveDirs()) {
            if (isUnder(real, dir)) {
                return true;
            }
        }
        return false;
    }

    /** 会话所属项目的目录（主目录=第一个；未分组/纯分组/目录已消失返回 null）。 */
    private Path projectDirOf(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        try {
            ProjectStore.Project project = projectStore.projectOfSession(sessionId);
            if (project == null) {
                return null;
            }
            for (String dir : project.dirs()) {
                Path path = Path.of(dir);
                if (Files.isDirectory(path)) {
                    return path;
                }
            }
            return null;
        } catch (Exception e) {
            log.debug("解析会话项目目录失败（按全局默认处理）: {}", e.getMessage());
            return null;
        }
    }

    /** 会话所属项目的环境变量覆盖（未归属项目/无配置返回空 map；显式配置不过滤）。 */
    public Map<String, String> projectEnvOf(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Map.of();
        }
        try {
            ProjectStore.Project project = projectStore.projectOfSession(sessionId);
            return project == null || project.env() == null ? Map.of() : project.env();
        } catch (Exception e) {
            log.debug("解析会话项目 env 失败（按无覆盖处理）: {}", e.getMessage());
            return Map.of();
        }
    }

    /** 路径段级归一化比较，避免前缀相同但非子目录（如 C:\\Users-evil）被误放行。 */
    private static boolean isUnder(Path child, Path parent) {
        Path c = child.toAbsolutePath().normalize();
        Path p = parent.toAbsolutePath().normalize();
        return c.startsWith(p);
    }

    // ==================== 内部：解析与持久化 ====================

    private List<Path> loadDirs(ShellProperties properties) {
        String stored = readStored(KEY_DIRS, null);
        List<Path> result = new ArrayList<>();
        if (stored != null && !stored.isBlank()) {
            try {
                List<String> raw = json.readValue(stored, new TypeReference<List<String>>() {
                });
                result.addAll(resolveDirs(raw));
            } catch (Exception e) {
                log.warn("允许目录解析失败，回退默认值: {}", e.getMessage());
                result.clear();
            }
        }
        if (result.isEmpty()) {
            // 首次初始化：默认目录 + 默认工作目录，保证开箱即可执行
            result.addAll(defaultDirs());
            Path defaultReal = defaultCwd();
            if (result.stream().noneMatch(defaultReal::startsWith)) {
                result.add(defaultReal);
            }
        }
        // 用户显式保存过的列表保持原样：移除默认目录后重启不会被偷偷加回
        return List.copyOf(result);
    }

    /** 首次默认允许目录：{@code ~/.himate}（应用数据）与用户目录。 */
    private List<Path> defaultDirs() {
        List<Path> list = new ArrayList<>();
        String home = System.getProperty("user.home");
        for (String raw : List.of(home + "/.himate", home)) {
            try {
                list.add(realPath(expand(raw)));
            } catch (Exception e) {
                log.warn("默认允许目录不可用: {} {}", raw, e.getMessage());
            }
        }
        return list;
    }

    private List<Path> resolveDirs(List<String> raw) {
        LinkedHashSet<Path> set = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) {
                continue;
            }
            Path target = expand(item);
            if (!Files.exists(target)) {
                throw new IllegalArgumentException("目录不存在：" + target);
            }
            if (!Files.isDirectory(target)) {
                throw new IllegalArgumentException("不是目录：" + target);
            }
            set.add(realPath(target));
        }
        return List.copyOf(set);
    }

    /** 展开 {@code ~} 并绝对化归一化（不解析符号链接）。 */
    private static Path expand(String raw) {
        String home = System.getProperty("user.home");
        String s = raw.trim();
        if (s.equals("~")) {
            s = home;
        } else if (s.startsWith("~/") || s.startsWith("~\\")) {
            s = home + s.substring(1);
        }
        return Path.of(s).toAbsolutePath().normalize();
    }

    /** 解析符号链接后的真实路径；不存在时退回归一化路径。 */
    private static Path realPath(Path path) {
        try {
            return path.toRealPath();
        } catch (Exception e) {
            return path.toAbsolutePath().normalize();
        }
    }

    /** 仅解析用户显式配置的 agent.shell.cwd；未配置返回 null（运行时动态读存储根）。 */
    private Path resolveExplicitDefaultCwd(ShellProperties properties) {
        String raw = properties.getCwd();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Path p = expand(raw);
        try {
            Files.createDirectories(p);
            return realPath(p);
        } catch (Exception e) {
            log.warn("显式默认工作目录创建失败，回退存储根: {}", e.getMessage());
            return null;
        }
    }

    private void persistDirs() {
        try {
            List<String> values = dirs.stream().map(Path::toString).toList();
            persist(KEY_DIRS, json.writeValueAsString(values));
        } catch (Exception e) {
            log.warn("允许目录保存失败: {}", e.getMessage());
        }
    }

    private void persist(String key, String value) {
        try {
            store.putConfig(key, value);
        } catch (Exception e) {
            log.warn("本地命令设置保存失败: key={} error={}", key, e.getMessage());
        }
    }

    private String readStored(String key, String fallback) {
        try {
            String v = store.getConfig(key);
            return v == null || v.isBlank() ? fallback : v;
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String normalizeMode(String raw) {
        String v = raw == null ? "" : raw.trim().toLowerCase();
        if (v.isEmpty()) {
            return DEFAULT_MODE;
        }
        // 模式层已下线 confirm 模式：存量 confirm 一律迁移为 auto（判定层 GUARDED 档与敏感写入确认链路不受影响）
        return "confirm".equals(v) ? "auto" : v;
    }

    /** 存库值清洗：空回退默认；关键字大小写归一；其余（自定义路径/损坏值）原样透传，运行时按降级链处理。 */
    private static String normalizeShell(String raw) {
        String v = raw == null ? "" : raw.trim();
        if (v.isEmpty()) {
            return DEFAULT_SHELL;
        }
        return SHELLS.stream().filter(v::equalsIgnoreCase).findFirst().orElse(v);
    }
}
