package top.dddpeter.himate.chat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.tools.ShellSettings;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * plan 模式计划自动存档（PLAN-PLAN-MODE-AUTOSAVE）：「只出计划」回合收口后，把模型输出的
 * 计划正文落盘到项目 {@code docs/plans/PLAN-yyyyMMdd-HHmmss-<slug>.md}。
 *
 * <p>服务端落盘而非模型写文件：plan 档写类工具全被拒（{@link ChatModeService} 能力面约束），
 * 这里不开口子。触发三条件——plan 档 + 正文带「—— 计划结束 ——」收尾标记 + 会话归属项目目录；
 * 缺一不落盘且零噪音。失败只告警不抛（与 emitUsage 同款吞异常纪律，不影响回合收尾）。
 */
@Component
public class PlanArchiveService {

    private static final Logger log = LoggerFactory.getLogger(PlanArchiveService.class);

    /** plan 档 system 提示约定的收尾标记（AssistantRegistry plan 注入同款）。 */
    public static final String PLAN_END_MARKER = "—— 计划结束 ——";

    /** 低于该字符数的计划视为碎问答，不落盘。 */
    static final int MIN_PLAN_CHARS = 200;

    /** 计划正文上限（字符）：超长截断后落盘——模型偶发输出超长计划，不做无界写盘。 */
    static final int MAX_PLAN_CHARS = 200_000;

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    /** 毫秒级时间戳：仅用于重名兜底（同一秒内同名文件）。 */
    private static final DateTimeFormatter TS_MS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");
    private static final int SLUG_MAX = 30;

    /** 各会话最近一次存档路径（手动「执行计划」链路读取；进程内，重启后丢失）。 */
    private final java.util.concurrent.ConcurrentHashMap<String, String> lastArchived =
            new java.util.concurrent.ConcurrentHashMap<>();

    private final ShellSettings shellSettings;
    private final ChatModeService chatModeService;

    public PlanArchiveService(ShellSettings shellSettings, ChatModeService chatModeService) {
        this.shellSettings = shellSettings;
        this.chatModeService = chatModeService;
    }

    /**
     * 回合收口时尝试存档；返回存档文件的绝对路径，未存档返回 null（非 plan 档/无标记/无项目/太短/失败）。
     */
    public String archiveIfPlan(String sessionId, String assistantText) {
        try {
            if (sessionId == null || assistantText == null || assistantText.isBlank()) {
                return null;
            }
            // 模式按「本回合快照」判定：用户在回合中途切档（plan→craft）不该让本回合计划不落盘
            if (!ChatModeService.PLAN.equals(chatModeService.turnModeOf(sessionId))) {
                return null;
            }
            int markerIdx = assistantText.indexOf(PLAN_END_MARKER);
            if (markerIdx < 0) {
                return null;
            }
            String body = assistantText.substring(0, markerIdx).strip();
            if (body.length() < MIN_PLAN_CHARS) {
                return null;
            }
            return archive(sessionId, body);
        } catch (Exception e) {
            log.warn("plan 模式计划存档失败（忽略）: sessionId={} error={}", sessionId, e.getMessage());
            return null;
        }
    }

    /**
     * 把一份计划正文存档到项目 {@code docs/plans/}（PLAN-AUTO-PLAN-EXECUTE T2：submitPlan 提交即存档，
     * 与 plan 档收口共用同一份写盘逻辑）。
     *
     * @return 存档文件绝对路径；无项目目录或写盘失败返回 null（失败只告警不抛）
     */
    public String archive(String sessionId, String body) {
        try {
            if (sessionId == null || body == null || body.isBlank()) {
                return null;
            }
            if (body.length() > MAX_PLAN_CHARS) {
                body = body.substring(0, MAX_PLAN_CHARS) + "\n\n（计划正文超长，已截断存档）";
            }
            Path projectDir = shellSettings.projectDirOfSession(sessionId);
            if (projectDir == null) {
                return null;
            }
            Path plansDir = projectDir.resolve("docs/plans");
            Files.createDirectories(plansDir);
            String slug = slugOf(body);
            Path target = plansDir.resolve("PLAN-" + LocalDateTime.now().format(TS) + "-" + slug + ".md");
            int suffix = 0;
            while (Files.exists(target) && suffix < 5) {
                suffix++;
                target = plansDir.resolve("PLAN-" + LocalDateTime.now().plusSeconds(suffix).format(TS)
                        + "-" + slug + ".md");
            }
            if (Files.exists(target)) {
                // 重名兜底：加毫秒级时间戳后缀（此前 CREATE_NEW 抛异常被吞 → 静默不落盘）
                target = plansDir.resolve("PLAN-" + LocalDateTime.now().format(TS_MS) + "-" + slug + ".md");
            }
            Files.writeString(target, withFooter(body, sessionId), StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE_NEW);
            lastArchived.put(sessionId, target.toString());
            log.info("计划已存档: sessionId={} file={}", sessionId, target);
            return target.toString();
        } catch (Exception e) {
            log.warn("计划存档失败（忽略）: sessionId={} error={}", sessionId, e.getMessage());
            return null;
        }
    }

    /** 最近一次存档路径（进程内，重启后丢失）：供手动「执行计划」链路按存档落清单。 */
    public String lastArchivePath(String sessionId) {
        return sessionId == null ? null : lastArchived.get(sessionId);
    }

    /** 从计划标题（首个 # 行）截 slug；无标题回退 plan。清洗文件系统非法字符。 */
    static String slugOf(String body) {
        String title = null;
        for (String line : body.split("\n")) {
            String t = line.strip();
            if (t.startsWith("#")) {
                title = t.replaceFirst("^#+\\s*", "").strip();
                break;
            }
        }
        if (title == null || title.isBlank()) {
            title = body.strip().split("\n")[0].strip();
        }
        if (title.isBlank()) {
            return "plan";
        }
        StringBuilder sb = new StringBuilder();
        title.codePoints().forEach(cp -> sb.appendCodePoint(safeCodePoint(cp)));
        // 按 code point 截断：按 char 截会把代理对切一半（emoji 变乱码）
        String slug = sb.toString();
        int cpCount = slug.codePointCount(0, slug.length());
        if (cpCount <= SLUG_MAX) {
            return slug;
        }
        return slug.substring(0, slug.offsetByCodePoints(0, SLUG_MAX));
    }

    /** 单个 code point 的文件名安全化：非法字符与控制符替为下划线，代理对原样保留。 */
    private static int safeCodePoint(int cp) {
        if (cp == '\\' || cp == '/' || cp == '*' || cp == '?' || cp == '"' || cp == '<'
                || cp == '>' || cp == '|' || cp == ':' || Character.isISOControl(cp)) {
            return '_';
        }
        return cp;
    }

    private static String withFooter(String body, String sessionId) {
        return body + "\n\n---\n<!-- HiMate plan 模式自动存档 · session " + sessionId
                + " · " + LocalDateTime.now().withNano(0) + " -->\n";
    }
}
