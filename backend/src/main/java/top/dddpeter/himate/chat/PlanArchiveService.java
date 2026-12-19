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

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
    private static final int SLUG_MAX = 30;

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
            if (!ChatModeService.PLAN.equals(chatModeService.modeOf(sessionId))) {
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
            Path projectDir = shellSettings.projectDirOfSession(sessionId);
            if (projectDir == null) {
                return null;
            }
            Path plansDir = projectDir.resolve("docs/plans");
            Files.createDirectories(plansDir);
            String fileName = "PLAN-" + LocalDateTime.now().format(TS) + "-" + slugOf(body) + ".md";
            Path target = plansDir.resolve(fileName);
            int suffix = 0;
            while (Files.exists(target) && suffix < 5) {
                suffix++;
                target = plansDir.resolve("PLAN-" + LocalDateTime.now().plusSeconds(suffix).format(TS)
                        + "-" + slugOf(body) + ".md");
            }
            Files.writeString(target, withFooter(body, sessionId), StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE_NEW);
            log.info("plan 模式计划已存档: sessionId={} file={}", sessionId, target);
            return target.toString();
        } catch (Exception e) {
            log.warn("plan 模式计划存档失败（忽略）: sessionId={} error={}", sessionId, e.getMessage());
            return null;
        }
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
        for (char c : title.toCharArray()) {
            sb.append(safeChar(c));
        }
        return sb.length() > SLUG_MAX ? sb.substring(0, SLUG_MAX) : sb.toString();
    }

    private static char safeChar(char c) {
        if (c == '\\' || c == '/' || c == '*' || c == '?' || c == '"' || c == '<' || c == '>'
                || c == '|' || c == ':' || Character.isISOControl(c)) {
            return '_';
        }
        return c;
    }

    private static String withFooter(String body, String sessionId) {
        return body + "\n\n---\n<!-- HiMate plan 模式自动存档 · session " + sessionId
                + " · " + LocalDateTime.now().withNano(0) + " -->\n";
    }
}
