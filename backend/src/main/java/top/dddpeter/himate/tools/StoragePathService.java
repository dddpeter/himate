package top.dddpeter.himate.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import top.dddpeter.himate.db.SessionMetaStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

/**
 * 存储根目录的运行时可变配置源（2026-12-11 设置页热切）：
 * {@code storage.local-path} 的唯一事实源——附件/媒体/会话记忆/消息副本/Shell 默认
 * 工作目录/files 静态映射全部经 {@link #root()} 现场取值，切路径即时生效、无需重启。
 *
 * <p>持久化：app_config 键 {@link #CONFIG_KEY}；缺省回退 yml/env 的
 * {@code storage.local-path}（桌面版=desktop.env STORAGE_LOCALPATH）。空串值视为
 * 未定制（恢复默认即写空串）。
 */
@Service
public class StoragePathService {

    private static final Logger log = LoggerFactory.getLogger(StoragePathService.class);

    public static final String CONFIG_KEY = "storage.local.path";

    private final SessionMetaStore metaStore;
    /** yml/env 兜底值（用户未定制时使用；恢复默认回退到这里）。 */
    private final String fallbackPath;
    private volatile Path root;
    private volatile boolean customized;

    public StoragePathService(SessionMetaStore metaStore,
                              @Value("${storage.local-path:/data/files}") String fallbackPath) {
        this.metaStore = metaStore;
        this.fallbackPath = fallbackPath == null || fallbackPath.isBlank()
                ? "/data/files" : fallbackPath;
        String saved = metaStore.getConfig(CONFIG_KEY);
        this.customized = saved != null && !saved.isBlank();
        // 启动时同样过黑名单：历史版本可能已把根存成系统目录，重启即重新暴露免鉴权读取面。
        // 违规时不阻断启动，回落 yml/env 兜底值并告警（否则旧配置会让应用起不来）。
        Path loaded = normalize(this.customized ? saved : this.fallbackPath);
        try {
            this.root = validateRoot(loaded);
        } catch (IllegalArgumentException e) {
            log.warn("已保存的存储目录不合规，回落兜底值: {} → {}", loaded, this.fallbackPath);
            this.customized = false;
            this.root = validateRoot(normalize(this.fallbackPath));
        }
        ensureDir(this.root, "存储根目录");
        log.info("存储根目录: {}（{}）", this.root, this.customized ? "用户设置" : "默认（yml/env）");
    }

    /** 当前存储根（所有消费方每次现场调用，不缓存 Path 成员）。 */
    public Path root() {
        return root;
    }

    /**
     * 存储根黑名单（2026-12-23 审计 P0）：{@code /files/**} 静态映射不在 {@code /api/} 下，
     * 被 {@code AuthFilter} 判为免鉴权——存储根一旦指向系统目录，即成为<i>无需登录</i>的
     * 任意文件读取面（设置页把根设为 {@code /} 或家目录即可读取整树）。故在入口处拒绝：
     * 文件系统根、家目录及其上级、系统敏感目录，以及各敏感点目录内部。
     */
    static final List<String> PROTECTED_DIRS =
            List.of(".ssh", ".gnupg", ".aws", ".kube", ".docker", ".himate", ".config");

    /** 系统级敏感根：其下全部内容不得作为存储根。 */
    static final List<String> SYSTEM_ROOTS =
            List.of("/etc", "/root", "/proc", "/sys", "/dev", "/boot", "/var/lib", "/usr", "/bin", "/sbin");

    /**
     * Windows 系统目录的环境变量名：值即目录真实位置（不写死盘符——系统可装在任意盘）。
     * {@code SYSTEM_ROOTS} 是 Linux 名单，Windows 上一个都对不上，系统目录此前完全不被拦截。
     */
    static final List<String> WINDOWS_SYSTEM_DIR_ENVS =
            List.of("WINDIR", "ProgramFiles", "ProgramFiles(x86)", "ProgramW6432", "ProgramData", "PUBLIC");

    /**
     * Windows 系统目录名兜底（不依赖环境变量）：某些启动方式（git-bash 继承）会丢
     * {@code ProgramFiles} 等变量，env 名单全部落空——{@code LogDirSettings.systemDirs} 的
     * Windows 分支早有此坑注释，本类此前没跟上。兜底按「user.home 所在盘根 + 目录名」直判
     * （口径与 LogDirSettings 完全一致），与 env 命中取并集：env 拿到的是任意盘的真实位置
     * （系统可装 D 盘）与 Users 下的 Public，兜底只覆盖默认 C 盘布局——互补，不重复不遗漏。
     */
    static final List<String> WINDOWS_SYSTEM_DIR_NAMES =
            List.of("Windows", "Program Files", "Program Files (x86)", "ProgramData");

    /**
     * Windows 兜底名单的候选盘根：user.home 的根 + env 可得的系统盘（WINDIR/SystemRoot 所在盘）。
     * 两者通常同为 C:\；home 在 D 盘（开发者常见）时 D 盘的 Program Files 也拦（虽属误伤风险
     * 极低的保守面，存储根本就不该设进任何盘的这些目录）。
     */
    static List<Path> windowsSystemRootsFallback() {
        java.util.ArrayList<Path> roots = new java.util.ArrayList<>();
        Path homeRoot = homeDir() == null ? null : homeDir().getRoot();
        if (homeRoot != null) {
            roots.add(homeRoot);
        }
        for (String env : List.of("WINDIR", "SystemRoot")) {
            String v = System.getenv(env);
            if (v != null && !v.isBlank()) {
                try {
                    Path r = Paths.get(v).toAbsolutePath().normalize().getRoot();
                    if (r != null && !roots.contains(r)) {
                        roots.add(r);
                    }
                } catch (java.nio.file.InvalidPathException ignored) {
                    // 值非法（含未展开引用等）：跳过，home 盘根兜底仍在
                }
            }
        }
        return roots;
    }

    /**
     * 校验存储根合法性，不合规抛 {@link IllegalArgumentException}（文案可直接回给设置页）。
     *
     * <p>按真实路径比对：符号链接指向敏感目录时同样被拒（词法 normalize 防不住）。
     */
    static Path validateRoot(Path candidate) {
        Path real = realOf(candidate);
        Path home = homeDir();
        if (real.getParent() == null) {
            throw new IllegalArgumentException("存储目录不能是文件系统根目录：" + real);
        }
        // 家目录及其任一上级（/home、/）都会把 ~/.himate（含 himate.db 与模型密钥）暴露出去
        if (home != null && (real.equals(home) || home.startsWith(real))) {
            throw new IllegalArgumentException("存储目录不能是用户家目录或其上级目录：" + real);
        }
        for (String name : PROTECTED_DIRS) {
            Path sensitive = home == null ? null : home.resolve(name);
            if (sensitive != null && (real.equals(sensitive) || real.startsWith(sensitive))) {
                throw new IllegalArgumentException("存储目录不能位于敏感目录内：" + real);
            }
        }
        for (String sys : SYSTEM_ROOTS) {
            Path sensitive = Paths.get(sys);
            if (real.equals(sensitive) || real.startsWith(sensitive)) {
                throw new IllegalArgumentException("存储目录不能位于系统目录内：" + real);
            }
        }
        for (String env : WINDOWS_SYSTEM_DIR_ENVS) {
            Path sensitive = systemDirFromEnv(env);
            if (sensitive != null && (real.equals(sensitive) || real.startsWith(sensitive))) {
                throw new IllegalArgumentException("存储目录不能位于系统目录内：" + real);
            }
        }
        // 兜底（env 丢失场景）：Windows 上按盘根 + 目录名直判，与 env 名单取并集。
        // 非 Windows 平台 user.home 盘根为 "/"，这些目录名都不会撞上，天然空转。
        if (hitsWindowsFallback(real, windowsSystemRootsFallback())) {
            throw new IllegalArgumentException("存储目录不能位于系统目录内：" + real);
        }
        return real;
    }

    /**
     * 兜底判定的纯函数形态（单测用）：给定候选盘根集合，验证路径是否落在任一「盘根+系统目录名」内。
     * 与 {@link #validateRoot} 内联判定同一份名单 {@link #WINDOWS_SYSTEM_DIR_NAMES}。
     */
    static boolean hitsWindowsFallback(Path real, List<Path> systemRoots) {
        for (Path root : systemRoots) {
            if (root == null) {
                continue;
            }
            for (String name : WINDOWS_SYSTEM_DIR_NAMES) {
                Path sensitive = root.resolve(name);
                if (real.equals(sensitive) || real.startsWith(sensitive)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 读环境变量指向的系统目录（真实路径）；变量缺失或值非法返回 null，跳过该项。
     * 值里的环境变量引用（如 {@code %SystemRoot%}）先展开。
     */
    private static Path systemDirFromEnv(String env) {
        String raw = System.getenv(env);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return realOf(Paths.get(expandEnvRefs(raw)).toAbsolutePath().normalize());
        } catch (java.nio.file.InvalidPathException e) {
            return null;
        }
    }

    /** 展开 {@code %VAR%} 形式的引用（Windows 环境变量的值里常这么写）。 */
    private static String expandEnvRefs(String value) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("%([A-Za-z0-9_()]+)%").matcher(value);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String resolved = System.getenv(m.group(1));
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(resolved == null ? "" : resolved));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 家目录的真实路径（解析失败或缺失时返回 null，由调用方跳过家目录相关判定）。 */
    private static Path homeDir() {
        String home = System.getProperty("user.home");
        if (home == null || home.isBlank()) {
            return null;
        }
        Path p = Paths.get(home);
        return p.getParent() == null ? null : realOf(p);
    }

    /** 真实路径：存在的解析符号链接，不存在的退回归一化绝对路径（与 FileTools.realOf 同口径）。 */
    private static Path realOf(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException | RuntimeException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    public boolean customized() {
        return customized;
    }

    /** yml/env 兜底路径（设置页「恢复默认」的展示与目标）。 */
    public String fallbackPath() {
        return fallbackPath;
    }

    /**
     * 切换存储根：目录会被创建；持久化到 app_config 并 volatile 立即生效。
     * 目录非空时调用方应引导走迁移流程（本方法不强制空目录）。
     *
     * @return 归一化后的新路径
     */
    public Path set(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("路径不能为空");
        }
        Path next = validateRoot(normalize(rawPath));
        if (next.equals(root)) {
            throw new IllegalArgumentException("与当前存储目录相同");
        }
        ensureDir(next, "新存储目录");
        metaStore.putConfig(CONFIG_KEY, next.toString());
        root = next;
        customized = true;
        log.info("存储根目录已切换: {}", next);
        return next;
    }

    /** 恢复默认（yml/env 值）：清空 app_config 定制值并切回。 */
    public Path resetToDefault() {
        metaStore.putConfig(CONFIG_KEY, "");
        customized = false;
        Path def = validateRoot(normalize(fallbackPath));
        ensureDir(def, "默认存储目录");
        root = def;
        log.info("存储根目录已恢复默认: {}", def);
        return def;
    }

    private static Path normalize(String raw) {
        return Paths.get(raw.trim()).toAbsolutePath().normalize();
    }

    private static void ensureDir(Path dir, String label) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalArgumentException(label + "无法创建: " + dir + "（" + e.getMessage() + "）");
        }
    }
}
