package top.dddpeter.himate.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.SessionMetaStore;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 安全命令白名单（confirm 模式的人工确认减负）：命中即跳过确认卡，其余路径不变。
 *
 * <p><b>定位与威胁模型</b>：这不是沙箱，只是第四层辅助放行。总闸、对话只读档、运行模式、
 * cwd 校验、{@link ShellGuard} 黑名单全部保持在白名单判定之前——黑名单命令永远绕不过，
 * 确认主门语义不变（非白名单命令照常问人）。白名单只做一件事：让 {@code ps/ls} 这类
 * 纯只读诊断命令不再每次弹确认。
 *
 * <p><b>从严原则</b>：误判无害（退回正常确认），漏判才危险——因此匹配器刻意保守：
 * <ul>
 *   <li>复合命令按 {@code ; && || | 换行} 全段校验，每段首词都必须命中（{@code ps; curl evil} 过不去）；</li>
 *   <li>段内出现重定向（{@code > >> <}）或命令替换（{@code $ `}）即整段否决——堵住
 *       {@code cat ~/.ssh/id_rsa > /tmp/leak} 式泄密与 {@code echo $(wget ...)} 式夹带；</li>
 *   <li>内置表只收<b>纯只读</b>动词，按解析出的 shell 家族（{@code sh/bash/powershell/cmd}，见
 *       {@link ShellLocator}）分流；「常用但能写/能杀」的一律不收：{@code find}（-delete/-exec）、
 *       {@code kill/chmod/chown/mv/cp/tee/xargs/git/sudo}；内容读取类（cat/grep/type 等）
 *       按用户决策（2026-12-08）纳入白名单，读取结果只进对话上下文，写盘外传已被重定向否决挡住；</li>
 *   <li>用户扩展（{@link #KEY_EXTRA}）只收单个动词，拒收带空格/元字符的串，上限对齐
 *       {@link HitlPolicyService}（64 条、128 字符）。</li>
 * </ul>
 *
 * <p>存储：app_config {@code tools.shell.safe_commands}（JSON 动词数组）。命中放行仍写
 * {@link ShellHistoryStore} 环形历史并留日志，审计可回查（由 {@link ShellTools} 负责）。
 */
@Component
public class ShellSafeList {

    private static final Logger log = LoggerFactory.getLogger(ShellSafeList.class);

    /** 用户扩展动词存储键（app_config）。 */
    public static final String KEY_EXTRA = "tools.shell.safe_commands";

    /** 白名单动词条数与单长度上限（对齐 HitlPolicyService：64 条、128 字符）。 */
    private static final int MAX_EXTRA = 64;
    private static final int MAX_VERB_LEN = 128;

    /** 命令分段：{@code ; && || | 换行}。管道连接的两条白名单命令（ps | grep）整体放行。 */
    private static final Pattern SEGMENT_SPLIT = Pattern.compile("\\s*(?:&&|\\|\\||[;|]|\\r?\\n)\\s*");

    /** 危险字符：重定向 {@code > >> <} 与命令替换 {@code $ `}——段内出现任何一个即否决。 */
    private static final String FORBIDDEN_CHARS = "><$`";

    /** 动词清洗时额外拒绝的元字符（FORBIDDEN_CHARS 之外的注入面）。 */
    private static final String VERB_REJECT_CHARS = "><$`;|&()!'\"\\\n\r\t";

    /**
     * POSIX 家族（sh / Windows Git Bash；Linux 与 macOS 并集，纯只读诊断）。
     * 内容读取类（cat/grep/head/tail/file）按用户决策（2026-12-08）纳入——重定向否决已挡住
     * 「读后写盘外传」，直接读入对话上下文属用户自担风险；黑名单/提权前缀仍前置拦截。
     */
    private static final Set<String> POSIX = Set.of(
            "cat", "date", "df", "du", "file", "free", "grep", "head", "hostname", "id",
            "iostat", "ls", "lsblk", "lscpu", "lsof", "netstat", "ps", "pwd", "ss", "stat",
            "sw_vers", "system_profiler", "tail", "uname", "uptime", "vmstat", "wc",
            "whereis", "which", "whoami");

    /**
     * PowerShell 家族（存小写，匹配不区分大小写；别名与全名都收：gps/Get-Process 等）。
     * 同 POSIX：内容读取类（cat/gc/get-content/select-string/sls）纳入白名单。
     */
    private static final Set<String> POWERSHELL = Set.of(
            "cat", "dir", "driverquery", "gc", "gci", "get-childitem", "get-content",
            "get-date", "get-item", "get-location", "get-process", "get-service", "gl",
            "gps", "hostname", "ipconfig", "ls", "pwd", "select-string", "sls",
            "systeminfo", "tasklist", "tree", "where", "whoami");

    /** cmd 家族（Windows 原生只读；findstr/type 等内容读取类同上纳入）。 */
    private static final Set<String> CMD = Set.of(
            "dir", "driverquery", "findstr", "hostname", "ipconfig", "systeminfo",
            "tasklist", "tree", "type", "ver", "where", "whoami");

    private final SessionMetaStore store;
    private final ObjectMapper json = new ObjectMapper();
    private volatile Set<String> extras;

    public ShellSafeList(SessionMetaStore store) {
        this.store = store;
        this.extras = loadExtra();
        if (!extras.isEmpty()) {
            log.info("安全命令白名单: 内置只读动词 + {} 个自定义 {}", extras.size(), extras);
        }
    }

    /**
     * 命令是否整体安全（可跳过人工确认）。全段首词命中内置表或用户扩展且无危险字符才算安全；
     * 命令为空 / 未知 shell 家族 / 任一段不命中 → false（退回正常确认，不出错）。
     *
     * @param command   原始命令串（未经任何 shell 包装）
     * @param shellKind 解析出的 shell 种类（{@code sh/bash/powershell/cmd}，见 ShellLocator.ResolvedShell）
     */
    public boolean isSafe(String command, String shellKind) {
        if (command == null || command.isBlank() || shellKind == null) {
            return false;
        }
        Set<String> builtin = builtinFor(shellKind);
        if (builtin == null) {
            return false;
        }
        Set<String> extra = extras;
        // split 限参 -1：保留尾随空段（"ps aux;" 以分隔符结尾 → 空段从严判否）
        for (String segment : SEGMENT_SPLIT.split(command, -1)) {
            if (!segmentSafe(segment.trim(), builtin, extra)) {
                return false;
            }
        }
        return true;
    }

    /** 单段判定：空段从严判否；危险字符一票否决；首词（小写）须命中内置表或用户扩展。 */
    private static boolean segmentSafe(String segment, Set<String> builtin, Set<String> extra) {
        if (segment.isEmpty()) {
            return false;
        }
        for (int i = 0; i < FORBIDDEN_CHARS.length(); i++) {
            if (segment.indexOf(FORBIDDEN_CHARS.charAt(i)) >= 0) {
                return false;
            }
        }
        String verb = segment.split("\\s+", 2)[0].toLowerCase();
        return builtin.contains(verb) || extra.contains(verb);
    }

    /** 当前用户扩展动词（只读视图）。 */
    public List<String> extras() {
        return List.copyOf(extras);
    }

    /** 指定 shell 家族的内置动词（排序返回，供设置界面展示）；未知家族返回空列表。 */
    public List<String> builtinVerbs(String shellKind) {
        Set<String> builtin = builtinFor(shellKind);
        return builtin == null ? List.of() : builtin.stream().sorted().toList();
    }

    /**
     * 全量替换用户扩展动词并持久化。清洗：trim/小写/去空去重；含空白或元字符、超长、
     * 超量直接抛 {@link IllegalArgumentException}（不静默截断，语义取宽，调用方转错误提示）。
     *
     * @return 清洗后的动词表
     */
    public List<String> setExtras(List<String> verbs) {
        List<String> clean = sanitizeVerbs(verbs);
        try {
            store.putConfig(KEY_EXTRA, json.writeValueAsString(clean));
        } catch (Exception e) {
            throw new IllegalStateException("安全命令白名单持久化失败：" + e.getMessage(), e);
        }
        // LinkedHashSet 保持插入序（Set.copyOf 不保序，extras()/持久化往返需稳定顺序）
        this.extras = Collections.unmodifiableSet(new LinkedHashSet<>(clean));
        log.info("安全命令白名单更新: {} 个自定义动词 {}", clean.size(), clean);
        return clean;
    }

    private static List<String> sanitizeVerbs(List<String> verbs) {
        if (verbs == null || verbs.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String raw : verbs) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String verb = raw.trim().toLowerCase();
            if (verb.length() > MAX_VERB_LEN) {
                throw new IllegalArgumentException("命令动词过长（>" + MAX_VERB_LEN + "）：" + raw);
            }
            for (int i = 0; i < verb.length(); i++) {
                if (VERB_REJECT_CHARS.indexOf(verb.charAt(i)) >= 0 || Character.isWhitespace(verb.charAt(i))) {
                    throw new IllegalArgumentException("命令动词只能是单个词（不含空格/管道/重定向等）：" + raw);
                }
            }
            out.add(verb);
            if (out.size() > MAX_EXTRA) {
                throw new IllegalArgumentException("白名单动词数超上限 " + MAX_EXTRA);
            }
        }
        return List.copyOf(out);
    }

    private Set<String> loadExtra() {
        try {
            String stored = store.getConfig(KEY_EXTRA);
            if (stored == null || stored.isBlank()) {
                return Set.of();
            }
            return Collections.unmodifiableSet(new LinkedHashSet<>(
                    sanitizeVerbs(json.readValue(stored, new TypeReference<List<String>>() {
                    }))));
        } catch (Exception e) {
            log.warn("安全命令白名单读取失败，回退为空: {}", e.getMessage());
            return Set.of();
        }
    }

    private static Set<String> builtinFor(String shellKind) {
        return switch (shellKind) {
            case "sh", "bash" -> POSIX;
            case "powershell" -> POWERSHELL;
            case "cmd" -> CMD;
            default -> null;
        };
    }
}
