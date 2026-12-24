package top.dddpeter.himate.runtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import top.dddpeter.himate.auth.AgentTokenService;

import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 子进程环境变量装配：把「当前登录用户的完整环境」合并后交给本机 spawn 的子进程
 * （ShellTools 命令执行、MCP stdio server），解决桌面应用链路下环境残缺问题。
 *
 * <p>动机：旧版 {@code ShellTools.safeEnv()} 白名单按大小写敏感精确匹配——Windows 注册表
 * 原生命名 {@code Path/ComSpec/SystemRoot/SystemDrive} 整批匹配失败被丢弃，node/git 等
 * OS 工具在子进程里不可用；且桌面应用从登录会话拉起后，用户新装的工具目录要重启才进 PATH。
 *
 * <p>合并策略（{@link #mergedUserEnv()}）：
 * <ul>
 *   <li>底座 = 父进程环境（{@link System#getenv()}）；</li>
 *   <li>Windows：叠加注册表机器级 + 用户级（{@code reg query}，用户级覆盖机器级，
 *       REG_EXPAND_SZ 做 %VAR% 展开）；PATH = 父进程 PATH 追加机器 + 用户 PATH
 *       （大小写不敏感去重），新装工具目录无需重启应用即生效（结果缓存 30 秒）；</li>
 *   <li>macOS：读 {@code /etc/paths} + {@code /etc/paths.d/*} 追加 PATH（GUI 应用常见
 *       PATH 残缺）；Linux：父进程环境通常完整，原样使用。</li>
 * </ul>
 *
 * <p>出口分两档：
 * <ul>
 *   <li>{@link #forShell}：shell 命令子进程 = 完整环境 − 凭证名变量（KEY/TOKEN/SECRET/PASSWORD
 *       子串，大小写不敏感）+ 显式覆盖（覆盖不过滤——显式配置即用户意图）。安全主门是
 *       总闸 + off/auto 运行模式 + {@link top.dddpeter.himate.tools.ShellGuard} 黑名单 +
 *       回环监听 + 文件工具路径约束，env 凭证过滤只是纵深防御；</li>
 *   <li>{@link #forMcpStdio}：MCP stdio server = 完整环境 + mcp.json env 覆盖（不滤凭证——
 *       桌面 MCP 客户端通行语义，env 本体由用户在配置里显式管理）；{@code inherit=false}
 *       时退化为极简基础环境 + 覆盖（封闭模式，对齐 MCP 规范的 env 字段语义）。</li>
 * </ul>
 *
 * <p>任何一步失败（reg 不可用、paths 文件缺失）都按父进程环境降级，绝不抛异常阻断工具执行。
 */
@Component
public class SubprocessEnv {

    private static final Logger log = LoggerFactory.getLogger(SubprocessEnv.class);

    /** Windows 机器级环境所在注册表键。 */
    private static final String MACHINE_ENV_KEY =
            "HKLM\\SYSTEM\\CurrentControlSet\\Control\\Session Manager\\Environment";
    /** Windows 用户级环境所在注册表键。 */
    private static final String USER_ENV_KEY = "HKCU\\Environment";

    /** 合并结果缓存 TTL：既避免每次 spawn 都查注册表，又保证新装目录 30 秒内生效。 */
    private static final long CACHE_TTL_MS = 30_000L;

    /** {@code inherit=false} 时保留的基础变量（大小写不敏感挑选）。 */
    private static final Set<String> BASE_VARS = Set.of(
            "PATH", "HOME", "USERPROFILE", "SYSTEMROOT", "SYSTEMDRIVE", "WINDIR",
            "COMSPEC", "TEMP", "TMP", "TMPDIR", "LANG", "LC_ALL", "TERM");

    /** reg query 输出行：名称 + 类型 + 值（值可含空格，取行剩余部分）。 */
    private static final Pattern REG_LINE = Pattern.compile("^(.+?)\\s+(REG_SZ|REG_EXPAND_SZ)\\s+(.*)$");
    /** %VAR% 占位符。 */
    private static final Pattern VAR_PATTERN = Pattern.compile("%([^%]+)%");

    private final boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    /** agent 回环凭证供给（Spring 注入；null = 测试直构，不注入凭证变量）。 */
    private final AgentTokenService agentToken;

    /** Spring 装配入口：存在两个构造器时必须显式标注，否则启动失败。 */
    @Autowired
    public SubprocessEnv(AgentTokenService agentToken) {
        this.agentToken = agentToken;
    }

    /** 测试直构：无凭证注入，行为与旧版完全一致。 */
    public SubprocessEnv() {
        this.agentToken = null;
    }

    private volatile Map<String, String> cache;
    private volatile long cacheAt;

    /** 合并后的完整用户环境（缓存 30 秒，返回快照，调用方可自由改写）。 */
    public Map<String, String> mergedUserEnv() {
        Map<String, String> snapshot = cache;
        if (snapshot != null && System.currentTimeMillis() - cacheAt < CACHE_TTL_MS) {
            return snapshot;
        }
        synchronized (this) {
            snapshot = cache;
            if (snapshot != null && System.currentTimeMillis() - cacheAt < CACHE_TTL_MS) {
                return snapshot;
            }
            snapshot = computeMerged();
            cache = snapshot;
            cacheAt = System.currentTimeMillis();
            log.debug("子进程环境合并完成: {} 项（windows={}）", snapshot.size(), windows);
            return snapshot;
        }
    }

    /** shell 命令子进程环境：完整用户环境 − 凭证名变量 + agent 回环凭证 + 显式覆盖（覆盖不过滤）。 */
    public Map<String, String> forShell(Map<String, String> overrides) {
        Map<String, String> env = filterCredentials(mergedUserEnv());
        appendAgentCredentials(env);
        applyOverrides(env, overrides);
        return env;
    }

    /**
     * agent 回环凭证注入（PLAN-AUTH 补充通道）：agent 用 curl 调本实例 API 时
     * 无浏览器登录态，靠 {@code X-Agent-Token} 头 + 实例凭证通过 AuthFilter。
     * 变量在凭证过滤之后写入（名字含 TOKEN，过滤名单会误伤）；显式 overrides 仍可覆盖。
     *
     * <p>先无条件清掉从父进程继承的同名变量：这两个变量的语义是「本实例」，
     * 继承来的值属于别的实例。典型串味场景——HiMate 的 shell 子进程里再起一个
     * HiMate（dev 跑 {@code mvn spring-boot:run}），子进程会拿到上一个实例的
     * base URL 指向错端口；{@code BASE_URL} 不含 KEY/TOKEN 字面，凭证过滤挡不住它。
     */
    private void appendAgentCredentials(Map<String, String> env) {
        env.remove(AgentTokenService.ENV_TOKEN);
        env.remove(AgentTokenService.ENV_BASE_URL);
        if (agentToken == null) {
            return;
        }
        env.put(AgentTokenService.ENV_TOKEN, agentToken.token());
        String baseUrl = agentToken.baseUrl();
        if (!baseUrl.isEmpty()) {
            env.put(AgentTokenService.ENV_BASE_URL, baseUrl);
        }
    }

    /**
     * MCP stdio server 子进程环境。
     *
     * @param entryEnv mcp.json 条目的 env 字段（显式覆盖，最高优先级）
     * @param inherit  true=继承完整用户环境（不滤凭证，桌面 MCP 通行语义）；
     *                 false=仅极简基础环境 + 覆盖（封闭模式）
     */
    public Map<String, String> forMcpStdio(Map<String, String> entryEnv, boolean inherit) {
        Map<String, String> env = inherit ? new LinkedHashMap<>(mergedUserEnv()) : minimalBase();
        applyOverrides(env, entryEnv);
        return env;
    }

    /**
     * 合并后的子进程 PATH 完整值（父进程 + 机器级 + 用户级追加去重；展示/诊断用）。
     * 理论上任何系统都有 PATH，解析不到时返回空串。
     */
    public String mergedPath() {
        String path = getVarIgnoreCase(mergedUserEnv(), "PATH");
        return path == null ? "" : path;
    }

    // ==================== 合并 ====================

    private Map<String, String> computeMerged() {
        Map<String, String> parent = System.getenv();
        Map<String, String> merged = new LinkedHashMap<>(parent);
        String parentPath = getVarIgnoreCase(parent, "PATH");
        if (windows) {
            Map<String, String> machine = queryRegistry(MACHINE_ENV_KEY);
            Map<String, String> user = queryRegistry(USER_ENV_KEY);
            // 机器级先入、用户级覆盖；REG_EXPAND_SZ 的 %VAR% 对「已合并视图 + 本级」展开
            Map<String, String> lookup = new LinkedHashMap<>(merged);
            lookup.putAll(machine);
            putAllExpanded(merged, machine, lookup);
            lookup = new LinkedHashMap<>(merged);
            lookup.putAll(user);
            putAllExpanded(merged, user, lookup);
            // PATH 重组：父进程 + 机器级 + 用户级 追加去重。
            // 注册表 PATH 本身是 REG_EXPAND_SZ（%SystemRoot% 等引用），必须同样展开，
            // 否则子进程拿到字面量 %VAR% 死条目（父进程展开版会掩盖它，父 PATH 缺失时暴露）
            Map<String, String> pathLookup = new LinkedHashMap<>(merged);
            pathLookup.putAll(machine);
            pathLookup.putAll(user);
            List<String> segments = new ArrayList<>();
            splitPath(parentPath, ';', segments);
            splitPath(expandVars(getVarIgnoreCase(machine, "PATH"), pathLookup, 5), ';', segments);
            splitPath(expandVars(getVarIgnoreCase(user, "PATH"), pathLookup, 5), ';', segments);
            putVar(merged, "Path", String.join(";", mergePathSegments(segments, true)));
        } else {
            appendUnixPaths(merged);
        }
        return Collections.unmodifiableMap(merged);
    }

    /** 机器/用户级环境并入目标：PATH 交给调用方重组，其余逐项 %VAR% 展开后覆盖写入。 */
    private static void putAllExpanded(Map<String, String> target, Map<String, String> source,
                                       Map<String, String> lookup) {
        for (Map.Entry<String, String> e : source.entrySet()) {
            if (e.getKey().equalsIgnoreCase("PATH")) {
                continue;
            }
            putVar(target, e.getKey(), expandVars(e.getValue(), lookup, 5));
        }
    }

    /** macOS GUI 应用 PATH 残缺：按 path_helper 约定追加 /etc/paths 与 /etc/paths.d/*。 */
    private void appendUnixPaths(Map<String, String> merged) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!os.contains("mac")) {
            return;
        }
        List<String> segments = new ArrayList<>();
        splitPath(getVarIgnoreCase(merged, "PATH"), ':', segments);
        readPathFile(Path.of("/etc/paths"), segments);
        try (Stream<Path> files = Files.list(Path.of("/etc/paths.d"))) {
            files.sorted().forEach(f -> readPathFile(f, segments));
        } catch (Exception ignored) {
            // 目录不存在属常态
        }
        putVar(merged, "PATH", String.join(":", mergePathSegments(segments, false)));
    }

    private static void readPathFile(Path file, List<String> segments) {
        try {
            for (String line : Files.readAllLines(file)) {
                if (!line.isBlank()) {
                    segments.add(line.strip());
                }
            }
        } catch (Exception ignored) {
            // 单个文件缺失跳过
        }
    }

    // ==================== 注册表 ====================

    /** 读取一个注册表环境键（REG_SZ/REG_EXPAND_SZ），任何失败返回空 map 降级。 */
    private Map<String, String> queryRegistry(String key) {
        try {
            Process p = new ProcessBuilder("reg", "query", key).start();
            boolean finished = p.waitFor(5, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                log.debug("注册表环境读取超时（按父进程环境降级）: {}", key);
                return Map.of();
            }
            String output;
            try (InputStream in = p.getInputStream()) {
                output = decodeConsole(in.readAllBytes());
            }
            return parseRegQueryOutput(output);
        } catch (Exception e) {
            log.debug("注册表环境读取失败（按父进程环境降级）: {} {}", key, e.getMessage());
            return Map.of();
        }
    }

    /**
     * 解析 {@code reg query} 输出。控制台程序重定向输出走 OEM 代码页（中文 Windows 为 GBK），
     * 值里可能出现中文路径，UTF-8 解码出现替换符时回退 GBK。
     * （包私有：AutoStartService 的 reg 读写复用；纯函数供单测。）
     */
    static String decodeConsole(byte[] bytes) {
        String utf8 = new String(bytes, StandardCharsets.UTF_8);
        if (!utf8.contains("�")) {
            return utf8;
        }
        try {
            return new String(bytes, Charset.forName("GBK"));
        } catch (Exception e) {
            return utf8;
        }
    }

    /**
     * 解析 reg query 输出行（纯函数，供单测）。
     * 行形如 {@code Path    REG_EXPAND_SZ    C:\x;%USERPROFILE%\y}；
     * 跳过键路径回显行、空行与默认值行（名称以 ( 开头）。
     */
    static Map<String, String> parseRegQueryOutput(String output) {
        Map<String, String> out = new LinkedHashMap<>();
        if (output == null || output.isBlank()) {
            return out;
        }
        for (String raw : output.split("\\r?\\n")) {
            String line = raw.strip();
            if (line.isEmpty()) {
                continue;
            }
            Matcher m = REG_LINE.matcher(line);
            if (!m.matches()) {
                continue;
            }
            String name = m.group(1).strip();
            if (name.startsWith("(")) {
                continue;
            }
            out.put(name, m.group(3));
        }
        return out;
    }

    // ==================== 纯函数：展开 / PATH / 过滤 ====================

    /** 展开 %VAR%（对 lookup 大小写不敏感取值；解析不到保留原样；限深度防循环）。 */
    static String expandVars(String value, Map<String, String> lookup, int maxDepth) {
        if (value == null || !value.contains("%")) {
            return value;
        }
        String cur = value;
        for (int i = 0; i < maxDepth; i++) {
            Matcher m = VAR_PATTERN.matcher(cur);
            StringBuilder sb = new StringBuilder(cur.length());
            boolean replaced = false;
            while (m.find()) {
                String rep = getVarIgnoreCase(lookup, m.group(1).strip());
                if (rep == null) {
                    continue;
                }
                replaced = true;
                m.appendReplacement(sb, Matcher.quoteReplacement(rep));
            }
            m.appendTail(sb);
            cur = sb.toString();
            if (!replaced) {
                break;
            }
        }
        return cur;
    }

    /** PATH 段去重（保持先出现顺序；Windows 下大小写不敏感）。 */
    static List<String> mergePathSegments(List<String> segments, boolean caseInsensitive) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String s : segments) {
            if (s == null || s.isBlank()) {
                continue;
            }
            String key = caseInsensitive ? s.toLowerCase(Locale.ROOT) : s;
            if (seen.add(key)) {
                out.add(s);
            }
        }
        return out;
    }

    /** 凭证名判定：KEY/TOKEN/SECRET/PASSWORD 子串（大小写不敏感）。 */
    static boolean isCredentialName(String name) {
        String u = name.toUpperCase(Locale.ROOT);
        return u.contains("KEY") || u.contains("TOKEN") || u.contains("SECRET") || u.contains("PASSWORD");
    }

    /** 剔除凭证名变量（大小写不敏感，修复旧白名单的遗留匹配缺陷）。 */
    static Map<String, String> filterCredentials(Map<String, String> env) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : env.entrySet()) {
            if (!isCredentialName(e.getKey())) {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    // ==================== map 小工具 ====================

    private Map<String, String> minimalBase() {
        Map<String, String> base = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : mergedUserEnv().entrySet()) {
            if (BASE_VARS.contains(e.getKey().toUpperCase(Locale.ROOT))) {
                base.put(e.getKey(), e.getValue());
            }
        }
        return base;
    }

    private static void applyOverrides(Map<String, String> env, Map<String, String> overrides) {
        if (overrides == null) {
            return;
        }
        for (Map.Entry<String, String> e : overrides.entrySet()) {
            if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null) {
                env.put(e.getKey(), e.getValue());
            }
        }
    }

    private static String getVarIgnoreCase(Map<String, String> map, String name) {
        if (map == null) {
            return null;
        }
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getKey().equalsIgnoreCase(name)) {
                return e.getValue();
            }
        }
        return null;
    }

    /** 覆盖写入并清掉大小写变体键（LinkedHashMap 键大小写敏感，避免 PATH/Path 并存）。 */
    private static void putVar(Map<String, String> map, String name, String value) {
        map.keySet().removeIf(k -> k.equalsIgnoreCase(name));
        map.put(name, value);
    }

    private static void splitPath(String raw, char sep, List<String> out) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        for (String s : raw.split(Pattern.quote(String.valueOf(sep)))) {
            if (!s.isBlank()) {
                out.add(s.strip());
            }
        }
    }
}
