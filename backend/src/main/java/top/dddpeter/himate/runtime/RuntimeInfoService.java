package top.dddpeter.himate.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import top.dddpeter.himate.logging.LogDirSettings;
import top.dddpeter.himate.memory.UserMemoryStore;
import top.dddpeter.himate.skills.SkillRegistry;
import top.dddpeter.himate.tools.FileStorageService;
import top.dddpeter.himate.tools.ShellSettings;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.stream.Stream;

/**
 * 运行环境快照：一个接口把「当前进程到底在用哪些目录/文件」讲清楚。
 *
 * <p>动机：SQLite 库、记忆文件、上传目录、日志目录、本地命令工作目录分散在 env、SQLite
 * 配置与默认值三处，排查问题（例如「日志写到哪了」「记忆为什么没生效」）时需要逐个翻配置。
 * 这里统一解析成绝对路径 + 存在性 + 大小，供「设置 → 运行环境」展示。
 *
 * <p>只读：不修改任何配置，也不因某个路径缺失而失败（缺失就是 exists=false）。
 */
@Service
public class RuntimeInfoService {

    private static final Logger log = LoggerFactory.getLogger(RuntimeInfoService.class);

    private final Environment env;
    private final UserMemoryStore userMemoryStore;
    private final FileStorageService fileStorageService;
    private final ShellSettings shellSettings;
    private final LogDirSettings logDirSettings;
    private final SkillRegistry skillRegistry;
    private final top.dddpeter.himate.config.McpManager mcpManager;
    private final org.springframework.jdbc.datasource.SimpleDriverDataSource appDataSource;
    private final SubprocessEnv subprocessEnv;

    /** 进程启动时间（Bean 创建时刻，与 Spring 启动基本同期）。 */
    private final long startedAt = System.currentTimeMillis();
    /** 构建期写入的版本/时间（pom 过滤生成 himate-version.properties）。 */
    private final Properties buildInfo = loadBuildInfo();

    public RuntimeInfoService(Environment env,
                              UserMemoryStore userMemoryStore,
                              FileStorageService fileStorageService,
                              ShellSettings shellSettings,
                              LogDirSettings logDirSettings,
                              SkillRegistry skillRegistry,
                              top.dddpeter.himate.config.McpManager mcpManager,
                              org.springframework.jdbc.datasource.SimpleDriverDataSource appDataSource,
                              SubprocessEnv subprocessEnv) {
        this.env = env;
        this.userMemoryStore = userMemoryStore;
        this.fileStorageService = fileStorageService;
        this.shellSettings = shellSettings;
        this.logDirSettings = logDirSettings;
        this.skillRegistry = skillRegistry;
        this.mcpManager = mcpManager;
        this.appDataSource = appDataSource;
        this.subprocessEnv = subprocessEnv;
    }

    /** 完整快照（app / java / os / env / paths 五段）。 */
    public Map<String, Object> snapshot() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("app", appInfo());
        root.put("java", javaInfo());
        root.put("os", osInfo());
        root.put("env", envInfo());
        root.put("paths", pathsInfo());
        return root;
    }

    /**
     * 实际监听端口：优先 {@code local.server.port}（Web 容器启动后由 Spring Boot 写入环境，
     * server.port=0 随机端口时是唯一真实来源），未就绪时退回 {@code server.port} 配置值。
     */
    private String actualPort() {
        String local = env.getProperty("local.server.port");
        if (local != null && !local.isBlank()) {
            return local;
        }
        return env.getProperty("server.port", "8080");
    }

    /**
     * 就绪摘要（PLAN-DESKTOP：桌面壳 sidecar 启动画面轮询用）。
     *
     * <p>刻意轻量：不遍历任何文件系统路径（snapshot() 会列日志目录、扫技能清单），
     * 壳在启动阶段高频轮询，这个端点只回答「服务起没起来」。能返回即代表 Web 容器已监听。
     */
    public Map<String, Object> readyInfo() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ready", true);
        m.put("name", env.getProperty("spring.application.name", "himate"));
        m.put("version", appVersion());
        m.put("port", actualPort());
        m.put("pid", ProcessHandle.current().pid());
        m.put("uptimeSeconds", Math.max(0, (System.currentTimeMillis() - startedAt) / 1000));
        return m;
    }

    private Map<String, Object> appInfo() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", env.getProperty("spring.application.name", "himate"));
        m.put("version", appVersion());
        m.put("buildTime", buildTime());
        m.put("profile", String.join(",", env.getActiveProfiles()));
        m.put("port", actualPort());
        m.put("startedAt", startedAt);
        m.put("uptimeSeconds", Math.max(0, (System.currentTimeMillis() - startedAt) / 1000));
        m.put("pid", ProcessHandle.current().pid());
        return m;
    }

    /** 读构建期注入的版本信息；资源缺失（IDE 直跑源码）时返回空表。 */
    private static Properties loadBuildInfo() {
        Properties p = new Properties();
        try (InputStream in = RuntimeInfoService.class.getClassLoader()
                .getResourceAsStream("himate-version.properties")) {
            if (in != null) {
                p.load(in);
            }
        } catch (IOException e) {
            log.warn("读取构建版本信息失败，回退 dev: {}", e.getMessage());
        }
        return p;
    }

    /**
     * 应用版本：优先构建期注入的 {@code himate.version}，其次 jar manifest 实现版本，
     * 都缺失（源码直跑）时显示 dev。
     */
    private String appVersion() {
        String v = buildInfo.getProperty("version", "").trim();
        if (!v.isEmpty() && !"dev".equals(v) && !v.startsWith("@")) {
            return v;
        }
        Package pkg = RuntimeInfoService.class.getPackage();
        String manifest = pkg == null ? null : pkg.getImplementationVersion();
        return manifest == null || manifest.isBlank() ? "dev" : manifest;
    }

    /** 构建时间（本地时区 yyyy-MM-dd HH:mm:ss），未知返回空串。 */
    private String buildTime() {
        String t = buildInfo.getProperty("buildTime", "").trim();
        if (t.isEmpty() || t.startsWith("@")) {
            return "";
        }
        // Maven 写入的是 UTC ISO-8601（2026-12-06T00:34:14Z），转成本地时区展示
        try {
            return DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                    .withZone(ZoneId.systemDefault())
                    .format(Instant.parse(t));
        } catch (DateTimeParseException e) {
            return t;
        }
    }

    private Map<String, Object> javaInfo() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("version", System.getProperty("java.version", ""));
        m.put("vendor", System.getProperty("java.vendor", ""));
        m.put("vmName", System.getProperty("java.vm.name", ""));
        m.put("vmVersion", System.getProperty("java.vm.version", ""));
        m.put("home", System.getProperty("java.home", ""));
        m.put("tmpDir", System.getProperty("java.io.tmpdir", ""));
        m.put("availableProcessors", Runtime.getRuntime().availableProcessors());
        m.put("maxMemoryMb", Runtime.getRuntime().maxMemory() / (1024 * 1024));
        m.put("usedMemoryMb", (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / (1024 * 1024));
        m.put("charset", System.getProperty("file.encoding", ""));
        return m;
    }

    private Map<String, Object> osInfo() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", System.getProperty("os.name", ""));
        m.put("version", System.getProperty("os.version", ""));
        m.put("arch", System.getProperty("os.arch", ""));
        m.put("userHome", System.getProperty("user.home", ""));
        m.put("userDir", System.getProperty("user.dir", ""));
        m.put("userName", System.getProperty("user.name", ""));
        return m;
    }

    /**
     * 子进程环境变量信息（{@link SubprocessEnv} 合并结果，本地命令与 MCP stdio 实际生效的那份）：
     * PATH 全量值、条目数，以及相对父进程新增的段（Windows 注册表机器级/用户级、macOS paths
     * 合并进来的部分）——「登录后新装的工具为什么不用重启就能用」的答案就在这里。
     */
    private Map<String, Object> envInfo() {
        Map<String, Object> m = new LinkedHashMap<>();
        String mergedPath = subprocessEnv.mergedPath();
        m.put("path", mergedPath);
        List<String> mergedSegments = splitSegments(mergedPath);
        m.put("pathEntries", mergedSegments.size());
        List<String> parentSegments = splitSegments(getenvIgnoreCase("PATH"));
        m.put("parentPathEntries", parentSegments.size());
        java.util.Set<String> parentLower = new java.util.HashSet<>();
        for (String seg : parentSegments) {
            parentLower.add(seg.toLowerCase(java.util.Locale.ROOT));
        }
        List<String> added = new ArrayList<>();
        for (String seg : mergedSegments) {
            if (!parentLower.contains(seg.toLowerCase(java.util.Locale.ROOT))) {
                added.add(seg);
            }
        }
        m.put("pathAdded", added);
        return m;
    }

    /** 父进程环境变量按大小写不敏感取值（Windows 原生键名为 Path）。 */
    private static String getenvIgnoreCase(String name) {
        for (Map.Entry<String, String> e : System.getenv().entrySet()) {
            if (e.getKey().equalsIgnoreCase(name)) {
                return e.getValue();
            }
        }
        return "";
    }

    /** 按 Windows/macOS/Linux 各自的分隔符切 PATH 段（当前进程跑在哪个平台就用哪个）。 */
    private static List<String> splitSegments(String path) {
        List<String> out = new ArrayList<>();
        if (path == null || path.isBlank()) {
            return out;
        }
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        String sep = os.contains("win") ? ";" : ":";
        for (String seg : path.split(java.util.regex.Pattern.quote(sep))) {
            if (!seg.isBlank()) {
                out.add(seg.strip());
            }
        }
        return out;
    }

    private Map<String, Object> pathsInfo() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("db", fileEntry(dbFile()));
        m.put("memoryDir", dirEntry(userMemoryStore.userPath().getParent()));
        m.put("userProfile", textFileEntry(userMemoryStore.userPath()));
        m.put("longTermMemory", textFileEntry(userMemoryStore.memoryPath()));
        m.put("storage", dirEntry(Path.of(fileStorageService.getRootPath())));
        m.put("shell", shellInfo());
        m.put("logs", logInfo());
        m.put("skills", skillInfo());
        m.put("mcp", mcpManager.configPaths());
        return m;
    }

    private Map<String, Object> shellInfo() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("allowed", shellSettings.enabled());
        m.put("mode", shellSettings.mode());
        m.put("defaultCwd", pathText(shellSettings.defaultCwd()));
        List<String> dirs = new ArrayList<>();
        for (Path p : shellSettings.dirs()) {
            dirs.add(pathText(p));
        }
        m.put("dirs", dirs);
        return m;
    }

    private Map<String, Object> logInfo() {
        Path dir = logDirSettings.current();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("dir", pathText(dir));
        m.put("source", logDirSettings.source());
        m.put("defaultDir", pathText(logDirSettings.defaultDir()));
        m.put("main", fileEntry(dir.resolve("himate.log")));
        m.put("error", fileEntry(dir.resolve("himate-error.log")));
        m.put("files", logFiles(dir));
        return m;
    }

    /** 日志目录内的文件清单（最多 40 条，按修改时间倒序，避免目录很大时拖慢界面）。 */
    private static List<Map<String, Object>> logFiles(Path dir) {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        List<Map<String, Object>> items = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(Files::isRegularFile)
                    .sorted((a, b) -> Long.compare(lastModified(b), lastModified(a)))
                    .limit(40)
                    .forEach(p -> items.add(fileEntry(p)));
        } catch (IOException e) {
            log.debug("列日志目录失败: {}", e.getMessage());
        }
        return items;
    }

    private Map<String, Object> skillInfo() {
        Map<String, Object> m = new LinkedHashMap<>();
        List<String> dirs = new ArrayList<>();
        for (Path p : skillRegistry.roots()) {
            dirs.add(pathText(p));
        }
        m.put("dirs", dirs);
        m.put("total", skillRegistry.list().size());
        m.put("active", skillRegistry.active().size());
        return m;
    }

    // ==================== 路径描述 ====================

    /** 实际在用的库文件：从数据源 JDBC URL 反解（去掉 jdbc:sqlite: 前缀），保证与真实连接一致。 */
    private Path dbFile() {
        String url = appDataSource.getUrl();
        String raw = url.startsWith("jdbc:sqlite:") ? url.substring("jdbc:sqlite:".length()) : url;
        return Path.of(raw);
    }

    private static long lastModified(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    private static String pathText(Path p) {
        return p == null ? "" : p.toAbsolutePath().normalize().toString();
    }

    /** 目录条目：路径 + 是否存在 + 直属文件数。 */
    private static Map<String, Object> dirEntry(Path dir) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", pathText(dir));
        boolean exists = dir != null && Files.isDirectory(dir);
        m.put("exists", exists);
        long count = 0;
        if (exists) {
            try (Stream<Path> stream = Files.list(dir)) {
                count = stream.filter(Files::isRegularFile).count();
            } catch (IOException ignored) {
                // 权限不足等场景按 0 处理，不影响整体展示
            }
        }
        m.put("fileCount", count);
        return m;
    }

    /** 文件条目：路径 + 是否存在 + 字节数。 */
    private static Map<String, Object> fileEntry(Path file) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", pathText(file));
        boolean exists = file != null && Files.isRegularFile(file);
        m.put("exists", exists);
        long size = 0;
        if (exists) {
            try {
                size = Files.size(file);
            } catch (IOException ignored) {
                // 读取失败按 0 处理
            }
        }
        m.put("sizeBytes", size);
        return m;
    }

    /** 文本文件条目：额外带上字符数与行数（记忆文件关心「有没有内容」）。 */
    private static Map<String, Object> textFileEntry(Path file) {
        Map<String, Object> m = fileEntry(file);
        if (Boolean.TRUE.equals(m.get("exists"))) {
            try {
                String text = Files.readString(file);
                m.put("chars", text.length());
                String trimmed = text.stripTrailing();
                m.put("lines", trimmed.isEmpty() ? 0 : trimmed.split("\n").length);
            } catch (IOException ignored) {
                // 编码异常等按缺省处理
            }
        }
        return m;
    }

    /** 供健康检查/测试复用的 JVM 摘要（不依赖任何业务 Bean）。 */
    public static Map<String, Object> jvmSummary() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("javaVersion", System.getProperty("java.version", ""));
        m.put("uptimeMs", ManagementFactory.getRuntimeMXBean().getUptime());
        return m;
    }
}
