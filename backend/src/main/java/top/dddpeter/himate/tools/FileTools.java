package top.dddpeter.himate.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.service.StopSignalRegistry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * 暴露给 LLM 的本地文件工具：读 / 写 / 精确编辑 / 列目录 / 正则检索。
 *
 * <p>为什么不让模型用 shell 读写文件：命令层经 shell 执行（Windows 优先 bash/PowerShell，见
 * {@link ShellLocator}），heredoc、引号、换行转义仍然容易出错，
 * 写文件正文还要过 ShellGuard 黑名单（正文里出现 {@code shutdown} 这类词会被整条拦下）。
 * 本工具的写入内容不经过 shell 解析，路径也由服务端校验，模型只需要给「路径 + 内容」。
 *
 * <p>权限：
 * <ul>
 *   <li>路径必须落在 {@link ShellSettings} 的允许目录内（与本地命令共用一套目录，不另设配置）。
 *       存在的文件按真实路径校验；新建文件按父目录的真实路径校验，符号链接绕不过去。</li>
 *   <li>总闸与模式沿用本地命令的 {@code off / confirm / auto}：off 时五个工具都不可用。</li>
 *   <li>只有<b>危险写入</b>才弹确认：修改已存在的敏感文件（密钥、构建清单、可执行脚本等）。
 *       其余写入自动通过；读类工具从不弹确认。</li>
 *   <li>覆盖已有文件前必须先读过它（按会话记录），防止模型凭想象盲写。</li>
 * </ul>
 *
 * <p>工具始终注册，开关在调用时读取——管理界面改设置后，已缓存的 assistant 即时生效。
 * 失败不抛异常，返回可读提示。
 */
@Component
public class FileTools {

    private static final Logger log = LoggerFactory.getLogger(FileTools.class);

    /** 单次读取/检索输出的字符上限：工具输出会进上下文，不能让一个大文件把窗口吃光。 */
    static final int MAX_OUTPUT_CHARS = 20_000;
    /** readFile 专用输出预算：读文件是分页续读的高频动作，20K 会把中文/长行文件切成几十行的碎片，
     *  模型被迫反复 start_line 续读（用户实测「还不如 shell 命令」）。140K 字符在 512K 窗口 +
     *  压缩保护已读内容（recentReadProbe）的前提下安全；配合重复读取硬拦截兜住「读了又忘再读」。
     *  grep 保持 20K（命中列表贵在精不在多）。 */
    static final int READ_OUTPUT_CHARS = 140_000;
    /** grep 每个文件最多读取的字节数：超出直接跳过（多半是数据文件或产物）。 */
    static final long GREP_MAX_FILE_BYTES = 2L * 1024 * 1024;
    /** read_file / edit_file 的文件大小上限：整文件进内存前的保护。 */
    static final long MAX_EDIT_FILE_BYTES = 8L * 1024 * 1024;

    /** readFile 未指定 max_lines 时的默认行数：4000 行 × READ_OUTPUT_CHARS 100K 兜底——
     *  典型源码/文档一次读完，长行由字符预算兜住，不再逼模型反复 start_line 续读。 */
    static final int DEFAULT_READ_LINES = 4000;
    /** grep / list_dir 的结果条数上限。 */
    static final int MAX_MATCHES = 200;
    /** 检索深度上限，防止在巨大的目录树里走太久。 */
    static final int MAX_DEPTH = 12;
    /** 单次 grep 的匹配总时限：灾难性回溯的正则跑到这里就收手。 */
    static final long GREP_MATCH_BUDGET_MS = 10_000L;
    /** 当前生效的匹配时限（默认 {@link #GREP_MATCH_BUDGET_MS}，单测可调）。 */
    long grepMatchBudgetMs = GREP_MATCH_BUDGET_MS;
    /** 检索时跳过的目录。 */
    static final Set<String> SKIP_DIRS = Set.of(
            ".git", ".hg", ".svn", "node_modules", "target", "build", "dist", ".idea", ".cache", "__pycache__");
    /** 读文件时先探测是否二进制：看开头这段里有没有 NUL 字节。 */
    private static final int BINARY_SNIFF_BYTES = 8192;

    /**
     * 敏感文件判定：命中文件名（不区分大小写）即视为敏感。修改<b>已存在</b>的这类文件需要确认。
     * 只看路径不看内容——新建一个叫 {@code .env} 的文件也要确认。
     */
    static final List<Pattern> SENSITIVE = List.of(
            // .env / .ENV.local / .Env.production——Windows 文件系统大小写不敏感，不忽略大小写等于没防
            Pattern.compile("^\\.env($|\\..*$)", Pattern.CASE_INSENSITIVE),
            Pattern.compile(".*(credentials|secrets?|tokens?|password|api[-_]?keys?).*",
                    Pattern.CASE_INSENSITIVE),                                     // api-keys.json / secrets.yaml …
            Pattern.compile("^(id_(rsa|dsa|ecdsa|ed25519)|authorized_keys)$", Pattern.CASE_INSENSITIVE),
            Pattern.compile(".*\\.(pem|key|p12|pfx|jks|keystore|crt|cer)$", Pattern.CASE_INSENSITIVE),
            Pattern.compile("^\\.?(npmrc|pypirc|netrc|gitconfig|git-credentials|dockerconfigjson|hgignore)$",
                    Pattern.CASE_INSENSITIVE),
            Pattern.compile("^config$", Pattern.CASE_INSENSITIVE),                   // ssh config / 工具配置，名字太泛，宁可多问
            Pattern.compile("^(pom\\.xml|build\\.gradle(\\.kts)?|settings\\.gradle(\\.kts)?"
                    + "|package\\.json|package-lock\\.json|pnpm-lock\\.yaml|yarn\\.lock|go\\.mod|go\\.sum|"
                    + "cargo\\.toml|cargo\\.lock|requirements.*\\.txt|poetry\\.lock|"
                    + "pyproject\\.toml|gemfile(\\.lock)?|composer\\.(json|lock))$",
                    Pattern.CASE_INSENSITIVE),
            Pattern.compile(".*(\\.bat|\\.cmd|\\.ps1|\\.sh|\\.bash|\\.zsh|\\.exe|\\.dll|\\.so|\\.dylib|\\.msi|\\.jar)$",
                    Pattern.CASE_INSENSITIVE),
            Pattern.compile("^(gradlew|mvnw|mvnw\\.cmd)$", Pattern.CASE_INSENSITIVE)); // 无后缀的包装脚本

    /** 本会话已读过的文件（按会话隔离，防止模型没看过内容就覆盖）。 */
    private final ConcurrentHashMap<String, ConcurrentHashMap<Path, ReadMark>> readBefore = new ConcurrentHashMap<>();
    /** 已读记录的保留时长：过期的在下次写入记录时顺手清掉，避免长期运行无限增长。 */
    static final long READ_MARK_TTL_MS = 6 * 60 * 60 * 1000L;

    /** 单文件记录的已读区间数上限：超出后提示降级为「N 段内容」，防无限增长。 */
    private static final int MAX_READ_RANGES = 16;

    /**
     * 会话内已读记录：最近读取时刻 + 读取时的文件 mtime + 已读行区间。
     * fileMtime 用于重读时判定「文件是否变过」（对比当前 mtime，精确不受时间戳粒度影响）；
     * 区间空 = 经写路径标记（防盲写用），重复读取提示对它不生效。
     */
    record ReadMark(long at, java.nio.file.attribute.FileTime fileMtime, List<long[]> ranges) {}

    private final ShellSettings settings;
    private final ShellConfirmService confirmService;
    private final ShellProperties properties;
    /** 确认请求的监听（流式链路据此往聊天窗口推确认卡），按会话持有：各会话的流可并发，不能全局覆盖。 */
    private final ConcurrentHashMap<String, ConfirmNotifier> notifiers = new ConcurrentHashMap<>();

    /** 确认请求登记通知：id 已入表，界面可以立即回执。 */
    @FunctionalInterface
    public interface ConfirmNotifier {
        void onRequested(String confirmId, String description, String kind);
    }

    /** 会话级对话模式（ask/plan 档拒绝写文件；null=单测等无装配场景不拦）。 */
    private final top.dddpeter.himate.chat.ChatModeService chatModeService;

    public FileTools(ShellSettings settings,
                     ShellConfirmService confirmService,
                     ShellProperties properties,
                     top.dddpeter.himate.chat.ChatModeService chatModeService,
                     StopSignalRegistry stopSignals) {
        this.settings = settings;
        this.confirmService = confirmService;
        this.properties = properties;
        this.chatModeService = chatModeService;
        StopCheck.bind(stopSignals);
    }

    /**
     * 只读档（ask/plan）写类工具统一入口门：拒绝即返回给模型的说明。
     * 读类工具（read/list_dir/grep）不经过此门。无会话上下文（memoryId=null）放行。
     */
    private String chatModeDenial(Object memoryId, String toolBrief) {
        String sid = memoryId == null ? null : memoryId.toString();
        if (sid == null || chatModeService == null || !chatModeService.readOnly(sid)) {
            return null;
        }
        return chatModeService.denial(sid, toolBrief);
    }

    /** 挂/摘某会话的确认通知（流式链路进 hub 前挂上，流结束摘除）；传 null 即摘除。 */
    public void setConfirmNotifier(String sessionId, ConfirmNotifier notifier) {
        if (sessionId == null) {
            return;
        }
        if (notifier == null) {
            notifiers.remove(sessionId);
        } else {
            notifiers.put(sessionId, notifier);
        }
    }

    /** 删会话时清理该会话的已读记录。 */
    public void clearSession(String sessionId) {
        if (sessionId != null) {
            readBefore.remove(sessionId);
            notifiers.remove(sessionId);
        }
    }

    // ==================== 读 ====================

    @Tool("读取本地文本文件的内容，带行号。典型源码/文档一次即可整读：默认最多 4000 行、"
            + "单次输出上限 10 万字符，超限时返回末尾会提示剩余情况，可用 start_line 继续读。"
            + "路径必须在允许目录内；二进制文件不会被读取。需要了解或引用某个文件时优先用它，而不是用 shell 的 cat/type。")
    public String readFile(
            @P(value = "文件路径，绝对路径或 ~ 开头", name = "path", required = true) String path,
            @P(value = "起始行号（从 1 起，可省略）", name = "start_line", required = false) Integer startLine,
            @P(value = "最多读取的行数，可省略", name = "max_lines", required = false) Integer maxLines,
            @ToolMemoryId Object memoryId) {
        String gate = gate();
        // 停止检查（真停止：工具边界立即自杀）
        StopCheck.throwIfStopped(memoryId);
        if (gate != null) {
            return gate;
        }
        try {
            Path file = resolve(memoryId, path);
            if (!Files.exists(file)) {
                return "文件不存在：" + file;
            }
            if (Files.isDirectory(file)) {
                return "这是一个目录，请用 list_dir 查看：" + file;
            }
            if (!Files.isReadable(file)) {
                return "文件不可读：" + file;
            }
            if (isBinary(file)) {
                return "这是二进制文件，无法按文本读取：" + file;
            }
            long size = Files.size(file);
            if (size > MAX_EDIT_FILE_BYTES) {
                return "文件过大（" + humanSize(size) + "），不能整文件读取。请用 grep 定位到具体内容，"
                        + "或用 shell 命令分段查看：" + file;
            }
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            int from = Math.max(1, startLine == null ? 1 : startLine);
            // 默认分段：整文件灌给模型会撑上下文触发压缩，压缩又把刚读的吃掉，模型再读——死循环温床
            int count = maxLines == null ? DEFAULT_READ_LINES : Math.max(1, maxLines);
            int to = Math.min(lines.size(), from - 1 + count);
            // 重复读取硬拦截（升级自提示级 repeatHint）：请求区间已全部读过且文件未变化 → 不再返回
            // 内容。事故实证：一个回合内同批文件反复重读烧掉 120+ 轮预算（「readFile 效率太低」）。
            // 内容仍在上下文（或被压缩归档可 recallHistory 找回）；要新内容请换未读区间或用 grep 定位。
            String blocked = repeatBlock(memoryId, file, from, Math.max(from, to));
            if (blocked != null) {
                return blocked;
            }

            StringBuilder sb = new StringBuilder();
            sb.append("【").append(file).append("｜共 ").append(lines.size()).append(" 行");
            if (from > 1 || to < lines.size()) {
                sb.append("｜显示第 ").append(from).append("–").append(Math.max(from, to)).append(" 行");
            }
            sb.append("】\n");
            // 重复读取提醒放头部（放尾部容易被长输出淹没）：本会话已读过且文件未变时才提示
            String repeat = repeatHint(memoryId, file);
            if (repeat != null) {
                sb.append(repeat).append('\n');
            }
            int width = String.valueOf(lines.size()).length();
            int shown = 0;
            boolean clippedLongLine = false;
            for (int i = from - 1; i < to; i++) {
                String line = String.format(Locale.ROOT, "%" + width + "d│ %s", i + 1, lines.get(i)) + "\n";
                if (sb.length() + line.length() > READ_OUTPUT_CHARS) {
                    if (shown == 0 && i == from - 1) {
                        // 起始行本身就超限（如压缩后的前端 bundle 单行几万字符）：截断该行并前进。
                        // 不能提示"用 start_line 继续"——那个提示会让模型对同一行原地重试
                        int budget = Math.max(200, READ_OUTPUT_CHARS - sb.length() - 120);
                        String clipped = lines.get(i).substring(0, Math.min(lines.get(i).length(), budget));
                        sb.append(String.format(Locale.ROOT, "%" + width + "d│ %s", i + 1, clipped)).append('\n')
                          .append("…【该行超长（").append(lines.get(i).length())
                          .append(" 字符）已截断，其余内容请用 grep 定位】\n");
                        shown++;
                        clippedLongLine = true;
                    } else {
                        sb.append("…【已达单次读取上限，请用 start_line=").append(i + 1).append(" 继续读取】\n");
                    }
                    break;
                }
                sb.append(line);
                shown++;
            }
            if (clippedLongLine) {
                // 截断发生在第一行：from+1..to 也未展示，续读起点必须是 from+1（沿用 to+1 会静默跳行）
                if (from < lines.size()) {
                    sb.append("…【还有 ").append(lines.size() - from).append(" 行未显示，请用 start_line=")
                            .append(from + 1).append(" 继续读取】\n");
                }
            } else if (to < lines.size() && sb.indexOf("已达单次读取上限") < 0) {
                sb.append("…【还有 ").append(lines.size() - to).append(" 行未显示，请用 start_line=")
                        .append(to + 1).append(" 继续读取】\n");
            }
            // 记录"读过"（供重复读取提示）：只记实际展示区间——评审 R2 实证，记请求区间会让
            // 预算截断后按 start_line 提示续读的请求被 repeatBlock 误拦（续读死路）
            markRead(memoryId, file, from, Math.max(from, from - 1 + shown));
            log.debug("readFile: {} lines={}", file, shown);
            return sb.toString();
        } catch (IOException e) {
            return "读取失败：" + e.getMessage();
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    @Tool("列出目录内容（文件与子目录，带大小），用于了解项目结构。会跳过 .git、node_modules、target 等目录。")
    public String listDir(
            @P(value = "目录路径，可省略（默认工作目录）", name = "path", required = false) String path,
            @P(value = "最多返回的条数，可省略", name = "max_entries", required = false) Integer maxEntries,
            @ToolMemoryId Object memoryId) {
        String gate = gate();
        // 停止检查（真停止：工具边界立即自杀）
        StopCheck.throwIfStopped(memoryId);
        if (gate != null) {
            return gate;
        }
        try {
            Path dir = (path == null || path.isBlank())
                    ? settings.defaultCwd(sessionIdOf(memoryId)) : resolve(memoryId, path);
            if (!Files.isDirectory(dir)) {
                return "目录不存在：" + dir;
            }
            int limit = maxEntries == null ? MAX_MATCHES : Math.max(1, Math.min(maxEntries, MAX_MATCHES));
            List<String> dirs = new ArrayList<>();
            List<String> files = new ArrayList<>();
            int truncated = 0;
            try (Stream<Path> children = Files.list(dir)) {
                for (Path c : (Iterable<Path>) children.sorted()::iterator) {
                    if (dirs.size() + files.size() >= limit) {
                        truncated++;
                        continue;
                    }
                    String name = c.getFileName().toString();
                    if (Files.isDirectory(c)) {
                        dirs.add(name + "/");
                    } else {
                        files.add(name + "  (" + humanSize(Files.size(c)) + ")");
                    }
                }
            }
            StringBuilder sb = new StringBuilder("【").append(dir).append("】\n");
            dirs.forEach(d -> sb.append(d).append('\n'));
            files.forEach(f -> sb.append(f).append('\n'));
            if (truncated > 0) {
                sb.append("…【另有 ").append(truncated).append(" 项未显示，可用 max_entries 调整】\n");
            }
            if (dirs.isEmpty() && files.isEmpty()) {
                sb.append("（空目录）\n");
            }
            return sb.toString();
        } catch (IOException e) {
            return "读取目录失败：" + e.getMessage();
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    /** grep 上下文行钳制上限：0-5，超出按 5 处理（上下文行不数匹配配额，只吃输出预算）。 */
    static final int GREP_MAX_CONTEXT_LINES = 5;

    /** 兼容旧签名的无上下文检索（单测与既有调用）。 */
    public String grep(String pattern, String path, String glob, Object memoryId) {
        return grep(pattern, path, glob, null, memoryId);
    }

    @Tool("在目录中按正则检索文本文件内容，返回 路径:行号: 内容。只在需要定位代码/配置里的某段文字时使用；"
            + "知道文件路径时直接 read_file 更快。context_lines 可带匹配行前后各 N 行（0-5），"
            + "一次看清命中处的结构，避免再整读文件。会跳过二进制文件、大文件与 .git/node_modules 等目录。")
    public String grep(
            @P(value = "正则表达式（Java 语法）", name = "pattern", required = true) String pattern,
            @P(value = "搜索目录，可省略（默认工作目录）", name = "path", required = false) String path,
            @P(value = "只搜索匹配此 glob 的文件名，如 *.java", name = "glob", required = false) String glob,
            @P(value = "每个匹配行前后附带上下文行数，0-5，可省略（默认 0）", name = "context_lines",
                    required = false) Integer contextLines,
            @ToolMemoryId Object memoryId) {
        String gate = gate();
        // 停止检查（真停止：工具边界立即自杀）
        StopCheck.throwIfStopped(memoryId);
        if (gate != null) {
            return gate;
        }
        Pattern rx;
        try {
            rx = Pattern.compile(pattern == null ? "" : pattern);
        } catch (PatternSyntaxException e) {
            return "正则表达式无效：" + e.getDescription();
        }
        int ctx = contextLines == null ? 0 : Math.max(0, Math.min(GREP_MAX_CONTEXT_LINES, contextLines));
        Path root;
        try {
            root = (path == null || path.isBlank())
                    ? settings.defaultCwd(sessionIdOf(memoryId)) : resolve(memoryId, path);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        if (!Files.isDirectory(root)) {
            return "目录不存在：" + root;
        }
        String nameGlob = glob == null || glob.isBlank() ? null : glob;
        // 文件 → 匹配行号（升序）。收集与格式化分离：带上下文时同一文件相邻命中合并成块，避免重复行
        Map<Path, List<Integer>> fileHits = new LinkedHashMap<>();
        int[] scanned = {0};
        long deadline = System.nanoTime() + grepMatchBudgetMs * 1_000_000L;
        try {
            Files.walkFileTree(root, EnumSet.noneOf(FileVisitOption.class), MAX_DEPTH, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    String dirName = dir.getFileName().toString().toLowerCase(Locale.ROOT);
                    if (!dir.equals(root) && SKIP_DIRS.contains(dirName)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    if (dir.equals(root) || isAllowedAny(dir)) {
                        return FileVisitResult.CONTINUE;
                    }
                    // 目录本身在允许范围外（如指向别处的链接）：不进去
                    return FileVisitResult.SKIP_SUBTREE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    int totalMatches = fileHits.values().stream().mapToInt(List::size).sum();
                    if (totalMatches >= MAX_MATCHES || Thread.currentThread().isInterrupted()) {
                        return FileVisitResult.TERMINATE;
                    }
                    // 循环内停止检查点：大目录遍历中用户点了停止，立即终止（抛 UserStoppedException）
                    StopCheck.throwIfStopped(memoryId);
                    // 符号链接文件不读：链接目标可能在允许目录外，isAllowedAny 只看路径字符串看不到目标
                    if (attrs.isSymbolicLink()) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (attrs.size() > GREP_MAX_FILE_BYTES || attrs.size() == 0) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (nameGlob != null && !matchesGlob(file.getFileName().toString(), nameGlob)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (!isAllowedAny(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    scanned[0]++;
                    try {
                        // 一次读入：既当二进制探测，也当正文来源，避免每个文件开两次流
                        byte[] bytes = Files.readAllBytes(file);
                        if (containsNul(bytes)) {
                            return FileVisitResult.CONTINUE;
                        }
                        List<String> lines = List.of(new String(bytes, StandardCharsets.UTF_8).split("\\r?\\n", -1));
                        for (int i = 0; i < lines.size() && totalMatches < MAX_MATCHES; i++) {
                            String line = lines.get(i);
                            if (rx.matcher(new DeadlineCharSequence(line, deadline)).find()) {
                                fileHits.computeIfAbsent(file, k -> new ArrayList<>()).add(i);
                                totalMatches++;
                            }
                        }
                    } catch (SearchTimeout t) {
                        // 正则超时要传到调用方，不能当"这个文件读不了"吞掉
                        throw t;
                    } catch (IOException | RuntimeException ignored) {
                        // 单个文件读不了（被占用/编码异常）不影响其余结果
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (SearchTimeout t) {
            return "检索超时（超过 " + grepMatchBudgetMs / 1000 + " 秒），正则可能过于复杂或目录太大。"
                    + "请换更简单的正则（避免嵌套量词），或缩小搜索目录、加 glob 限定文件名。";
        } catch (IOException e) {
            return "检索失败：" + e.getMessage();
        }
        if (fileHits.isEmpty()) {
            return "在 " + scanned[0] + " 个文件里没有找到匹配 \"" + pattern + "\"。";
        }
        int totalMatches = fileHits.values().stream().mapToInt(List::size).sum();
        StringBuilder sb = new StringBuilder();
        sb.append("【匹配 ").append(totalMatches).append(" 处 / ").append(fileHits.size()).append(" 个文件");
        if (ctx > 0) {
            sb.append("，含前后各 ").append(ctx).append(" 行上下文");
        }
        if (totalMatches >= MAX_MATCHES) {
            sb.append("，已达上限，可缩小目录或加 glob");
        }
        sb.append("】\n");
        if (appendGrepBlocks(root, fileHits, ctx, sb)) {
            sb.append("…【输出已达上限，请缩小范围】\n");
        }
        return sb.toString();
    }

    /**
     * 把命中按文件组装成块（相邻命中的上下文区间合并，不重复输出同一行）写入 sb。
     * 匹配行前缀 {@code 行号: }、上下文行前缀 {@code 行号│ }；返回 true=因输出预算截断。
     */
    private static boolean appendGrepBlocks(Path root, Map<Path, List<Integer>> fileHits, int ctx,
                                            StringBuilder sb) {
        for (var e : fileHits.entrySet()) {
            List<Integer> idxs = e.getValue();
            List<String> lines;
            try {
                lines = Files.readAllLines(e.getKey(), StandardCharsets.UTF_8);
            } catch (IOException ignored) {
                lines = List.of();
            }
            int n = lines.size();
            String rel = root.relativize(e.getKey()).toString();
            int[] merged = mergeRanges(idxs, ctx, n);
            for (int r = 0; r < merged.length; r += 2) {
                for (int i = merged[r]; i <= merged[r + 1]; i++) {
                    boolean isMatch = idxs.contains(i);
                    String text = lines.isEmpty() ? "" : lines.get(i);
                    if (text.length() > 300) {
                        text = text.substring(0, 300) + "…";
                    }
                    String out = rel + ":" + (i + 1) + (isMatch ? ": " : "│ ") + text.strip() + "\n";
                    if (sb.length() + out.length() > MAX_OUTPUT_CHARS) {
                        return true;
                    }
                    sb.append(out);
                }
            }
        }
        return false;
    }

    /** 把命中行号扩上上下文后合并成若干 [from,to]（0 基、闭区间、互不重叠且升序）。 */
    private static int[] mergeRanges(List<Integer> idxs, int ctx, int lineCount) {
        List<int[]> rs = new ArrayList<>();
        for (int i : idxs) {
            int from = Math.max(0, i - ctx);
            int to = Math.min(lineCount - 1, i + ctx);
            if (!rs.isEmpty() && from <= rs.get(rs.size() - 1)[1] + 1) {
                rs.get(rs.size() - 1)[1] = Math.max(rs.get(rs.size() - 1)[1], to);
            } else {
                rs.add(new int[]{from, to});
            }
        }
        int[] out = new int[rs.size() * 2];
        for (int i = 0; i < rs.size(); i++) {
            out[i * 2] = rs.get(i)[0];
            out[i * 2 + 1] = rs.get(i)[1];
        }
        return out;
    }

    // ==================== 写 ====================

    @Tool("把一段内容整体写入本地文件（覆盖已有文件，或新建文件）。父目录不存在会自动创建。"
            + "写入内容原样落盘，不经过 shell，不需要转义。覆盖已有文件前必须先用 read_file 读过它；"
            + "只改文件的一小部分时优先用 edit_file。")
    public String writeFile(
            @P(value = "文件路径，绝对路径或 ~ 开头", name = "path", required = true) String path,
            @P(value = "完整的文件内容", name = "content", required = true) String content,
            @ToolMemoryId Object memoryId) {
        String gate = gate();
        // 停止检查（真停止：工具边界立即自杀）
        StopCheck.throwIfStopped(memoryId);
        if (gate != null) {
            return gate;
        }
        String modeDenial = chatModeDenial(memoryId, "写入文件 " + path);
        if (modeDenial != null) {
            return modeDenial;
        }
        if (content == null) {
            return "content 不能为空（要清空文件请传空字符串）。";
        }
        try {
            Path file = resolveForWrite(memoryId, path);
            boolean exists = Files.exists(file);
            if (exists && Files.isDirectory(file)) {
                return "这是一个目录，不能当文件写入：" + file;
            }
            if (exists && !hasRead(memoryId, file))                {
                return "要覆盖的文件还没读过。请先 read_file 了解现有内容，再决定是整体覆盖还是用 edit_file 修改："
                        + file;
            }
            // 敏感文件不管新建还是覆盖都要确认：新建一个 .env 同样可能埋下隐患
            String denied = confirmIfDangerous(memoryId, isSensitive(file),
                    (exists ? "覆盖敏感文件：" : "新建敏感文件：") + file, "write_file");
            if (denied != null) {
                return denied;
            }
            Files.createDirectories(file.getParent());
            Files.writeString(file, content, StandardCharsets.UTF_8);
            log.debug("writeFile: {} bytes={} existed={}", file,
                    content.getBytes(StandardCharsets.UTF_8).length, exists);
            // 刚写的内容视为已读：连续写入不必重读
            markRead(memoryId, file);
            return "已" + (exists ? "覆盖" : "创建") + "文件 " + file + "（"
                    + content.getBytes(StandardCharsets.UTF_8).length + " 字节）。";
        } catch (IOException e) {
            return "写入失败：" + e.getMessage();
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    @Tool("精确修改文件：把 old_text 替换成 new_text。old_text 必须在文件中恰好出现一次（包含足够上下文以保证唯一），"
            + "行尾差异会被宽容处理。需要一次改多处时改用 edit_file_batch（更快且各处互不干扰）。"
            + "修改前必须先用 read_file 读过该文件。返回修改前后的差异。")
    public String editFile(
            @P(value = "文件路径", name = "path", required = true) String path,
            @P(value = "要被替换的原文（必须唯一匹配）", name = "old_text", required = true) String oldText,
            @P(value = "替换后的新内容", name = "new_text", required = true) String newText,
            @ToolMemoryId Object memoryId) {
        String gate = gate();
        // 停止检查（真停止：工具边界立即自杀）
        StopCheck.throwIfStopped(memoryId);
        if (gate != null) {
            return gate;
        }
        String modeDenial = chatModeDenial(memoryId, "修改文件 " + path);
        if (modeDenial != null) {
            return modeDenial;
        }
        if (oldText == null || oldText.isEmpty()) {
            return "old_text 不能为空。";
        }
        if (oldText.equals(newText)) {
            return "old_text 与 new_text 相同，没有需要修改的地方。";
        }
        try {
            Path file = resolveForWrite(memoryId, path);
            if (!Files.exists(file)) {
                return "文件不存在：" + file + "（新建文件请用 write_file）";
            }
            if (Files.isDirectory(file)) {
                return "这是一个目录：" + file;
            }
            if (isBinary(file)) {
                return "这是二进制文件，无法按文本编辑：" + file;
            }
            long size = Files.size(file);
            if (size > MAX_EDIT_FILE_BYTES) {
                return "文件过大（" + humanSize(size) + "），不能用 edit_file 修改，请改用 shell 命令：" + file;
            }
            if (!hasRead(memoryId, file)) {
                return "修改前必须先用 read_file 读过这个文件：" + file;
            }
            String denied = confirmIfDangerous(memoryId, isSensitive(file), "修改敏感文件：" + file, "edit_file");
            if (denied != null) {
                return denied;
            }
            String source = Files.readString(file, StandardCharsets.UTF_8);
            BomSource bom = stripBom(source);
            ReplaceResult result = replaceOnce(bom.text(), oldText, newText == null ? "" : newText);
            if (result.error() != null) {
                return result.error();
            }
            Files.writeString(file, bom.withBom(result.after()), StandardCharsets.UTF_8);
            log.debug("editFile: {} deltaChars={}", file, result.after().length() - result.before().length());
            markRead(memoryId, file);
            return "已修改 " + file + "（" + result.changedLines() + " 行变化）。\n"
                    + "【替换前】\n" + clip(result.oldBlock()) + "\n【替换后】\n" + clip(result.newBlock());
        } catch (IOException e) {
            return "修改失败：" + e.getMessage();
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    /** 一次调用在同一个文件里完成多处精确替换（借鉴 pi 的 edits 数组语义：各 old_text 都对原始文件唯一匹配）。 */
    @Tool("在一个文件里一次完成多处精确替换（比连续多次 edit_file 更快且各处互不干扰）。"
            + "edits_json 是 JSON 数组，每个元素形如 {\"old_text\": \"原文\", \"new_text\": \"新文\"}；"
            + "每个 old_text 都对「原始文件」唯一匹配（不是增量匹配），且各处匹配区间不得重叠。"
            + "示例：[{\"old_text\": \"int a = 1;\", \"new_text\": \"int a = 2;\"}]。"
            + "只改一处时请仍用 edit_file。修改前必须先用 read_file 读过该文件。")
    public String editFileBatch(
            @P(value = "文件路径", name = "path", required = true) String path,
            @P(value = "替换清单 JSON 数组：[{\"old_text\":\"原文\",\"new_text\":\"新文\"}, ...]",
                    name = "edits_json", required = true) String editsJson,
            @ToolMemoryId Object memoryId) {
        String gate = gate();
        // 停止检查（真停止：工具边界立即自杀）
        StopCheck.throwIfStopped(memoryId);
        if (gate != null) {
            return gate;
        }
        String modeDenial = chatModeDenial(memoryId, "批量修改文件 " + path);
        if (modeDenial != null) {
            return modeDenial;
        }
        List<String[]> edits;
        try {
            edits = parseEdits(editsJson);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        if (edits.isEmpty()) {
            return "edits_json 是空数组，没有需要修改的地方。";
        }
        try {
            Path file = resolveForWrite(memoryId, path);
            if (!Files.exists(file)) {
                return "文件不存在：" + file;
            }
            if (Files.isDirectory(file)) {
                return "这是一个目录：" + file;
            }
            if (isBinary(file)) {
                return "这是二进制文件，无法按文本编辑：" + file;
            }
            long size = Files.size(file);
            if (size > MAX_EDIT_FILE_BYTES) {
                return "文件过大（" + humanSize(size) + "），不能用 edit_file_batch 修改，请改用 shell 命令：" + file;
            }
            if (!hasRead(memoryId, file)) {
                return "修改前必须先用 read_file 读过这个文件：" + file;
            }
            String denied = confirmIfDangerous(memoryId, isSensitive(file), "修改敏感文件：" + file, "edit_file");
            if (denied != null) {
                return denied;
            }
            String source = Files.readString(file, StandardCharsets.UTF_8);
            BomSource bom = stripBom(source);
            BatchReplaceResult result = replaceMany(bom.text(), edits);
            if (result.error() != null) {
                return result.error();
            }
            Files.writeString(file, bom.withBom(result.after()), StandardCharsets.UTF_8);
            log.debug("editFileBatch: {} applied={} deltaChars={}", file, result.applied(),
                    result.after().length() - result.before().length());
            markRead(memoryId, file);
            StringBuilder out = new StringBuilder();
            out.append("已修改 ").append(file).append("（").append(result.applied())
                    .append(" 处替换，").append(result.changedLines()).append(" 行变化）。");
            int blocks = 0;
            for (ReplaceResult r : result.appliedList()) {
                if (out.length() > MAX_OUTPUT_CHARS) {
                    out.append("…【其余替换结果省略，文件已全部写入】");
                    break;
                }
                out.append("\n【第 ").append(++blocks).append(" 处】\n【替换前】\n").append(clip(r.oldBlock()))
                        .append("\n【替换后】\n").append(clip(r.newBlock()));
            }
            return out.toString();
        } catch (IOException e) {
            return "修改失败：" + e.getMessage();
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    // ==================== 权限与安全 ====================

    /** off 时返回拒绝提示；否则返回 null。 */
    private String gate() {
        if (!settings.enabled() || "off".equals(settings.mode())) {
            return "本地文件能力未开启（可在 设置 → 本地工具 打开开关）。";
        }
        return null;
    }

    /** 解析并校验一个已存在文件的路径（读类用）。相对路径按会话所属项目目录（或全局默认）解析。 */
    private Path resolve(Object memoryId, String raw) {
        Path target = expand(memoryId, raw);
        Path real = realOf(target);
        if (!isAllowedAny(real)) {
            throw new IllegalArgumentException("路径不在允许范围内：" + real
                    + "（可在 设置 → 本地工具 中添加允许目录）");
        }
        return real;
    }

    /**
     * 解析并校验一个绝对路径的已存在文件（HTTP 文件预览端点用，无会话上下文）。
     * 与读类工具同一套安全口径：真实路径解析（符号链接落地后判定）+ 允许目录白名单。
     */
    public Path resolveForPreview(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("path 不能为空");
        }
        Path target = Path.of(raw.trim());
        if (!target.isAbsolute()) {
            throw new IllegalArgumentException("需要绝对路径：" + raw);
        }
        Path real = realOf(target);
        if (!isAllowedAny(real)) {
            throw new IllegalArgumentException("路径不在允许范围内：" + real
                    + "（可在 设置 → 本地工具 中添加允许目录）");
        }
        return real;
    }

    /**
     * 解析并校验一个写入目标：文件存在则按真实路径校验；不存在（新建）则解析最近的已存在祖先的真实路径，
     * 符号链接指向允许目录之外时在这里被挡下。
     *
     * <p>已存在的目标/祖先必须能解析出真实路径，否则拒绝：悬空符号链接（目标不存在）写的时候会跟随链接，
     * 把文件创建到允许目录之外，不能像读类那样退回未解析的路径。
     */
    private Path resolveForWrite(Object memoryId, String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("path 不能为空");
        }
        Path target = expand(memoryId, raw);
        Path real;
        if (Files.isSymbolicLink(target)) {
            // 链接本身：必须解析得出目标。悬空链接写的时候会跟随，把文件建到链接指向的地方
            real = realStrict(target, "拒绝写入悬空符号链接：" + target);
        } else if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            real = realStrict(target, "拒绝写入：路径解析不了：" + target);
        } else {
            // 新建：目标不存在，校验最近的已存在祖先的真实路径（链接指向别处时在这里被挡下）
            Path existing = target;
            while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
                existing = existing.getParent();
            }
            Path anchor = existing == null ? target.getRoot()
                    : realStrict(existing, "拒绝写入悬空符号链接：" + existing);
            real = anchor.resolve(existing == null ? target : existing.relativize(target)).normalize();
        }
        if (!isAllowedAny(real)) {
            throw new IllegalArgumentException("路径不在允许范围内：" + real
                    + "（可在 设置 → 本地工具 中添加允许目录）");
        }
        return real;
    }

    /** 是否落在任一有效允许目录内（用户配置 ∪ 项目目录）。允许目录本身按真实路径比较，防「允许目录是链接」的误判。 */
    private boolean isAllowedAny(Path real) {
        for (Path dir : settings.effectiveDirs()) {
            if (real.startsWith(realOf(dir))) {
                return true;
            }
        }
        return false;
    }

    /** 真实路径：存在的解析符号链接，不存在（或解析失败）的退回归一化绝对路径。 */
    private static Path realOf(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException | RuntimeException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    /** 写入用的真实路径：必须解析得了，解析不了（悬空链接等）按 {@code danglingMessage} 拒绝。 */
    private static Path realStrict(Path path, String danglingMessage) {
        try {
            return path.toRealPath();
        } catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException(danglingMessage);
        }
    }

    /** {@code ~} 展开 + 绝对化（相对路径按会话所属项目目录解析，未归属项目用全局默认）。 */
    private Path expand(Object memoryId, String raw) {
        String home = System.getProperty("user.home");
        String s = raw.trim();
        if (s.equals("~")) {
            s = home;
        } else if (s.startsWith("~/") || s.startsWith("~\\")) {
            s = home + s.substring(1);
        }
        Path p = Path.of(s);
        return p.isAbsolute() ? p.normalize()
                : settings.defaultCwd(sessionIdOf(memoryId)).resolve(p).normalize();
    }

    /** 敏感文件判定：文件名命中名单。 */
    static boolean isSensitive(Path file) {
        return isSensitiveName(file.getFileName() == null ? "" : file.getFileName().toString());
    }

    /**
     * 按文件名判定敏感。Windows 允许文件名带尾随空格/点但文件系统会剥掉：
     * 新建 "evil.bat " 实际落盘 evil.bat——按剥掉后的名字再判一次
     * （Windows 上 Path.of 会直接拒绝这类名字，此变体主要防 Unix 侧绕过）。
     */
    static boolean isSensitiveName(String name) {
        if (matchesSensitive(name)) {
            return true;
        }
        String stripped = name.replaceAll("[. ]+$", "");
        return !stripped.equals(name) && matchesSensitive(stripped);
    }

    private static boolean matchesSensitive(String name) {
        for (Pattern p : SENSITIVE) {
            if (p.matcher(name).matches()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 危险写入 → 登记确认并阻塞等待回执。返回 null 表示放行，否则是给模型看的拒绝说明。
     * 登记先于通知：界面拿到 id 时请求一定已入表。
     */
    private String confirmIfDangerous(Object memoryId, boolean dangerous, String description, String kind) {
        if (!dangerous) {
            return null;
        }
        // 先取会话再登记：审批随活跃回合落盘（审计）；登记先于通知，界面拿到 id 时已入表
        String sid = sessionIdOf(memoryId);
        String id = confirmService.request(sid, description, description, kind);
        ConfirmNotifier n = sid == null ? null : notifiers.get(sid);
        if (n != null) {
            try {
                n.onRequested(id, description, kind);
            } catch (Exception e) {
                log.warn("确认通知失败: session={} confirmId={} {}", sid, id, e.getMessage());
            }
        }
        boolean approved = confirmService.await(id, properties.getConfirmTimeoutSeconds());
        if (!approved) {
            return "用户未允许这次操作（" + description + "）。不要换别的方式达成同一件事，请向用户说明后等待指示。";
        }
        return null;
    }

    private void markRead(Object memoryId, Path file) {
        markRead(memoryId, file, List.of(), (java.nio.file.attribute.FileTime) null);
    }

    /** 记录一次带区间的读取（重复读取提示用）；区间按文件合并，封顶 {@link #MAX_READ_RANGES}。 */
    private void markRead(Object memoryId, Path file, int from, int to) {
        java.nio.file.attribute.FileTime mtime;
        try {
            mtime = Files.getLastModifiedTime(file);
        } catch (Exception e) {
            mtime = java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis());
        }
        markRead(memoryId, file, List.of(new long[]{from, to}), mtime);
    }

    private void markRead(Object memoryId, Path file, List<long[]> ranges, java.nio.file.attribute.FileTime fileMtime) {
        String sid = sessionIdOf(memoryId);
        if (sid != null) {
            long now = System.currentTimeMillis();
            ConcurrentHashMap<Path, ReadMark> set =
                    readBefore.computeIfAbsent(sid, k -> new ConcurrentHashMap<>());
            // 顺手清理过期记录（6 小时前的"已读"不再算数：文件可能早就变了）
            set.entrySet().removeIf(e -> now - e.getValue().at() > READ_MARK_TTL_MS);
            set.compute(file, (k, old) -> {
                if (old == null || now - old.at() > READ_MARK_TTL_MS
                        || old.ranges().isEmpty() || old.ranges().size() >= MAX_READ_RANGES) {
                    return new ReadMark(now, fileMtime, new ArrayList<>(ranges));
                }
                List<long[]> merged = new ArrayList<>(old.ranges());
                merged.addAll(ranges);
                return new ReadMark(now, fileMtime, merged);
            });
        }
    }

    private boolean hasRead(Object memoryId, Path file) {
        String sid = sessionIdOf(memoryId);
        ConcurrentHashMap<Path, ReadMark> set = sid == null ? null : readBefore.get(sid);
        ReadMark mark = set == null ? null : set.get(file);
        return mark != null && System.currentTimeMillis() - mark.at() <= READ_MARK_TTL_MS;
    }

    /**
     * 重复读取提示（PLAN-CONTEXT-ANCHOR L5）：本会话此前读过该文件、且文件此后未变化时，
     * 提醒模型上下文里已有内容。事故实证：一个回合内同批文件反复重读烧掉 120+ 轮预算，
     * 把 128K 上下文灌爆。提示级不阻断——模型确需重看时忽略即可。
     */
    private String repeatHint(Object memoryId, Path file) {
        String sid = sessionIdOf(memoryId);
        ConcurrentHashMap<Path, ReadMark> set = sid == null ? null : readBefore.get(sid);
        ReadMark mark = set == null ? null : set.get(file);
        if (mark == null || mark.ranges().isEmpty()
                || System.currentTimeMillis() - mark.at() > READ_MARK_TTL_MS) {
            return null;
        }
        try {
            // 与「读取时刻的 mtime」完整精度比较：ext4 纳秒/NTFS 100ns 级粒度远细于毫秒，
            // 同毫秒内连续写入也能判定出变化（截断到毫秒会在虚拟线程压进同一毫秒时误拦）
            if (!Files.getLastModifiedTime(file).equals(mark.fileMtime())) {
                return null;   // 读取后文件被改过：上下文里的旧内容不可信，不提示
            }
        } catch (Exception e) {
            return null;
        }
        List<long[]> rs = mark.ranges();
        String rangesText;
        if (rs.size() > 3) {
            rangesText = rs.size() + " 段内容";
        } else {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < rs.size(); i++) {
                if (i > 0) {
                    sb.append('、');
                }
                long[] r = rs.get(i);
                if (r[1] >= Integer.MAX_VALUE / 2) {
                    sb.append("全文");
                } else {
                    sb.append("第 ").append(r[0]).append('–').append(r[1]).append(" 行");
                }
            }
            rangesText = sb.toString();
        }
        return "⚠ 重复读取提醒：本会话此前已读取过该文件" + rangesText
                + "，原文仍在上下文中且文件未变化。如无新变化请勿重复读取；确需重看请忽略本提示。";
    }

    /**
     * 重复读取硬拦截：请求区间 [from,to] 被本会话已读区间完全覆盖、且文件此后未变化时返回
     * 拦截文案（内容不重复返回）；否则返回 null 放行。区间空（写路径标记）不拦。
     * 读取后文件被改过（mtime 与读取时刻不等）时上下文里的旧内容不可信，放行。
     */
    private String repeatBlock(Object memoryId, Path file, int from, int to) {
        String sid = sessionIdOf(memoryId);
        ConcurrentHashMap<Path, ReadMark> set = sid == null ? null : readBefore.get(sid);
        ReadMark mark = set == null ? null : set.get(file);
        if (mark == null || mark.ranges().isEmpty()
                || System.currentTimeMillis() - mark.at() > READ_MARK_TTL_MS) {
            return null;
        }
        try {
            if (!Files.getLastModifiedTime(file).equals(mark.fileMtime())) {
                return null;
            }
        } catch (Exception e) {
            return null;
        }
        // 已读区间合并后判定覆盖（区间至多 16 段，直接线性扫描）
        List<long[]> sorted = new ArrayList<>(mark.ranges());
        sorted.sort(java.util.Comparator.comparingLong(r -> r[0]));
        int reached = from;
        for (long[] r : sorted) {
            if (r[0] > reached) {
                break;
            }
            reached = Math.max(reached, (int) Math.min(r[1], Integer.MAX_VALUE / 2 - 1));
            if (reached >= to) {
                break;
            }
        }
        if (reached < to) {
            return null;   // 只覆盖了部分：放行补读缺口（repeatHint 仍会提示）
        }
        return "⛔ 重复读取拦截：该文件第 " + from + "–" + to + " 行本会话已完整读取且内容未变化，"
                + "原文仍在上下文中（若已被压缩归档，用 recallHistory 检索）。请直接使用已有内容；"
                + "要定位具体片段用 grep（可带 context_lines）；确有新区间要读再用 start_line。";
    }

    /**
     * 压缩保护探针（AutoCompactingChatMemory.planDegrade 用）：该会话窗口内是否有任何
     * readFile 记录。窗口内的 readFile 工具结果不参与占位降级——读了又忘再读是烧轮预算
     * 的大头。探针按会话粒度（不精确到文件），足够挡住主要损耗。
     */
    static final long READ_PROTECT_MS = 30 * 60 * 1000L;

    public boolean wasReadRecently(String sessionId) {
        if (sessionId == null) {
            return false;
        }
        ConcurrentHashMap<Path, ReadMark> set = readBefore.get(sessionId);
        if (set == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        return set.values().stream().anyMatch(m -> now - m.at() <= READ_PROTECT_MS);
    }

    private static String sessionIdOf(Object memoryId) {
        return memoryId == null ? null : memoryId.toString();
    }

    // ==================== 纯函数：替换与探测 ====================

    /** 一次替换的结果。error 非空表示失败（未匹配 / 多处匹配）。 */
    record ReplaceResult(String before, String after, String oldBlock, String newBlock,
                         int changedLines, String error) {
    }

    /**
     * 恰好一次的替换。匹配时把文件与 old_text 的行尾都归一成 {@code \n} 再比较，
     * 所以 CRLF 文件里用 LF 写的 old_text 也能命中；替换后沿用文件原有的行尾风格。
     */
    static ReplaceResult replaceOnce(String source, String oldText, String newText) {
        String eol = source.contains("\r\n") ? "\r\n" : "\n";
        String norm = normalize(source);
        String needle = normalize(oldText);
        int at = norm.indexOf(needle);
        if (at < 0) {
            return new ReplaceResult(null, null, null, null, 0,
                    "没有找到要替换的内容。请用 read_file 核对原文（注意缩进与空白字符）后重试。");
        }
        if (norm.indexOf(needle, at + 1) >= 0) {
            return new ReplaceResult(null, null, null, null, 0,
                    "要替换的内容在文件里出现了多处，无法确定改哪一处。请在 old_text 里多带上几行上下文，保证唯一匹配。");
        }
        String replacement = normalize(newText);
        String afterNorm = norm.substring(0, at) + replacement + norm.substring(at + needle.length());
        String after = eol.equals("\r\n") ? afterNorm.replace("\n", "\r\n") : afterNorm;
        int changed = countLines(oldText) + countLines(newText);
        return new ReplaceResult(source, after, oldText, newText, changed, null);
    }

    private static String normalize(String s) {
        return s.replace("\r\n", "\n");
    }

    private static int countLines(String s) {
        return (int) normalize(s).split("\n", -1).length;
    }

    // ==================== BOM 与批量替换（借鉴 pi 的 edits 数组语义） ====================

    /** 源文件 BOM 状态：UTF-8 BOM 剥离后参与匹配（模型写 old_text 不会带 BOM），写回时原样归还。 */
    private record BomSource(String text, boolean hadBom) {
        String withBom(String text) {
            return hadBom ? "\uFEFF" + text : text;
        }
    }

    private static BomSource stripBom(String source) {
        if (source.startsWith("\uFEFF")) {
            return new BomSource(source.substring(1), true);
        }
        return new BomSource(source, false);
    }

    /** 批量替换结果：appliedList 按原始顺序给出每处的替换前后块（供模型回执）。 */
    record BatchReplaceResult(String before, String after, int changedLines, int applied,
                              List<ReplaceResult> appliedList, String error) {
    }

    private static BatchReplaceResult batchError(String message) {
        return new BatchReplaceResult(null, null, 0, 0, List.of(), message);
    }

    /**
     * 多处替换：每个 old_text 都对「原始文件」唯一匹配（不是增量匹配——前面替换不影响后面的定位），
     * 区间不得重叠；行尾处理与 {@link #replaceOnce} 同口径（归一匹配、写回沿用原风格）。
     */
    static BatchReplaceResult replaceMany(String source, List<String[]> edits) {
        String eol = source.contains("\r\n") ? "\r\n" : "\n";
        String norm = normalize(source);
        int[][] ranges = new int[edits.size()][];
        String[] replacements = new String[edits.size()];
        for (int i = 0; i < edits.size(); i++) {
            String[] edit = edits.get(i);
            String needle = normalize(edit[0]);
            if (needle.isEmpty()) {
                return batchError("第 " + (i + 1) + " 处替换的 old_text 为空。");
            }
            int at = norm.indexOf(needle);
            if (at < 0) {
                return batchError("第 " + (i + 1) + " 处替换没有找到匹配内容。请用 read_file 核对原文（注意缩进与空白字符）后重试。");
            }
            if (norm.indexOf(needle, at + 1) >= 0) {
                return batchError("第 " + (i + 1) + " 处替换的 old_text 在文件里出现多处。请多带上下文保证唯一匹配。");
            }
            ranges[i] = new int[]{at, at + needle.length()};
            replacements[i] = normalize(edit[1] == null ? "" : edit[1]);
        }
        Integer[] order = new Integer[edits.size()];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        java.util.Arrays.sort(order, (a, b) -> Integer.compare(ranges[a][0], ranges[b][0]));
        for (int i = 1; i < order.length; i++) {
            if (ranges[order[i]][0] < ranges[order[i - 1]][1]) {
                return batchError("第 " + (order[i - 1] + 1) + " 与第 " + (order[i] + 1)
                        + " 处替换的匹配区间重叠，请把两处合并成一个 old_text。");
            }
        }
        StringBuilder afterNorm = new StringBuilder(norm);
        for (int i = edits.size() - 1; i >= 0; i--) {
            afterNorm.replace(ranges[i][0], ranges[i][1], replacements[i]);
        }
        String after = "\r\n".equals(eol) ? afterNorm.toString().replace("\n", "\r\n") : afterNorm.toString();
        int changed = 0;
        List<ReplaceResult> appliedList = new ArrayList<>(edits.size());
        for (int i = 0; i < edits.size(); i++) {
            changed += countLines(edits.get(i)[0]) + countLines(replacements[i]);
            appliedList.add(new ReplaceResult(source, after, edits.get(i)[0], replacements[i], 0, null));
        }
        return new BatchReplaceResult(source, after, changed, edits.size(), appliedList, null);
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper EDITS_MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /**
     * edits_json 解析：JSON 数组，元素 {"old_text": ..., "new_text": ...}。
     * 结构错误抛 IllegalArgumentException（带精确指引），由调用方的 catch 返回给模型。
     */
    private static List<String[]> parseEdits(String editsJson) {
        if (editsJson == null || editsJson.isBlank()) {
            throw new IllegalArgumentException("edits_json 不能为空。");
        }
        com.fasterxml.jackson.databind.JsonNode root;
        try {
            root = EDITS_MAPPER.readTree(editsJson);
        } catch (Exception e) {
            throw new IllegalArgumentException("edits_json 不是合法 JSON：" + e.getMessage()
                    + "。示例：[{\"old_text\": \"int a = 1;\", \"new_text\": \"int a = 2;\"}]");
        }
        if (!root.isArray()) {
            throw new IllegalArgumentException("edits_json 必须是 JSON 数组。示例："
                    + "[{\"old_text\": \"int a = 1;\", \"new_text\": \"int a = 2;\"}]");
        }
        List<String[]> edits = new ArrayList<>();
        for (var node : root) {
            if (!node.has("old_text") || !node.has("new_text")) {
                throw new IllegalArgumentException("edits_json 第 " + (edits.size() + 1)
                        + " 个元素缺少 old_text 或 new_text 字段。");
            }
            edits.add(new String[]{node.get("old_text").asText(), node.get("new_text").asText()});
        }
        return edits;
    }

    /** 探测二进制：开头一段里有 NUL 字节即视为二进制。只看实际读到的字节，未读满的缓冲尾部不算。 */
    static boolean isBinary(Path file) throws IOException {
        byte[] head = new byte[BINARY_SNIFF_BYTES];
        int read;
        try (var in = Files.newInputStream(file)) {
            read = in.readNBytes(head, 0, BINARY_SNIFF_BYTES);
        }
        for (int i = 0; i < read; i++) {
            if (head[i] == 0) {
                return true;
            }
        }
        return false;
    }

    /** 前 {@link #BINARY_SNIFF_BYTES} 字节内是否出现 NUL。 */
    static boolean containsNul(byte[] bytes) {
        int limit = Math.min(bytes.length, BINARY_SNIFF_BYTES);
        for (int i = 0; i < limit; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }

    /** 正则匹配超时。 */
    static final class SearchTimeout extends RuntimeException {
        SearchTimeout(String message) {
            super(message, null, false, false);
        }
    }

    /**
     * 带时限的字符序列：正则引擎每读一个字符都会经过 {@link #charAt}，在这里检查截止时间。
     * 灾难性回溯的正则没法从中途打断，这是唯一可靠的退出点。
     */
    private static final class DeadlineCharSequence implements CharSequence {
        private final CharSequence inner;
        private final long deadline;
        private int ticks;

        DeadlineCharSequence(CharSequence inner, long deadline) {
            this.inner = inner;
            this.deadline = deadline;
        }

        @Override
        public int length() {
            return inner.length();
        }

        @Override
        public char charAt(int index) {
            if (++ticks % 256 == 0 && System.nanoTime() > deadline) {
                throw new SearchTimeout("正则匹配超时");
            }
            return inner.charAt(index);
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new DeadlineCharSequence(inner.subSequence(start, end), deadline);
        }

        @Override
        public String toString() {
            return inner.toString();
        }
    }

    /** 简化的 glob：仅支持 {@code *} 与 {@code ?}，按整个文件名匹配，不区分大小写。 */
    static boolean matchesGlob(String name, String glob) {
        StringBuilder rx = new StringBuilder();
        for (char c : glob.toCharArray()) {
            if (c == '*') {
                rx.append(".*");
            } else if (c == '?') {
                rx.append('.');
            } else {
                rx.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(rx.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(name).matches();
    }

    private static String clip(String block) {
        if (block == null) {
            return "";
        }
        return block.length() > 1500 ? block.substring(0, 1500) + "…[截断，共 " + block.length() + " 字符]" : block;
    }

    private static String humanSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0);
    }
}
