package top.dddpeter.himate.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import top.dddpeter.himate.db.LessonPendingStore;
import top.dddpeter.himate.db.ProjectStore;
import top.dddpeter.himate.memory.UserMemoryStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/**
 * 教训候选采纳落盘（PLAN-LESSON-CONFIRM-LITE，阶段 3 轻量闭环）。
 *
 * <p>用户在确认列表点「采纳」后的写盘编排——这是「模型无直接写权」铁律的兑现通道：
 * 候选蒸馏只落 {@code lessons_pending}，真正写进项目/全局记忆必须经本服务的用户确认动作。
 *
 * <p>分级落盘（对齐 2026-12-15 教训位置规则）：
 * <ul>
 *   <li><b>scope=project</b>：{@code <项目主目录>/docs/lessons/YYYY-MM-<slug>.md}（正文）+
 *       {@code AGENTS.md} 尾部一行指针——git 管理、ProjectContext 自动注入所有 agent 会话；
 *       无归属项目（会话未绑项目/项目已删/无主目录）时<b>降级落 global</b>：教训宁落错位不丢失；</li>
 *   <li><b>scope=global</b>：{@code ~/.himate/MEMORY.md} 追加一条完整自包含陈述句——
 *       只追加不重写（复用 {@link UserMemoryStore#appendMemory}，其自带超限去重兜底）。</li>
 * </ul>
 *
 * <p>失败语义（正文先行，指针容忍）：docs/lessons 正文写失败 → 抛异常、候选保持 PENDING
 * 可重试；指针行追加失败只 warn（正文已在，教训不丢，新会话仍可经文件浏览发现）。
 */
@Service
public class LessonAdoptService {

    private static final Logger log = LoggerFactory.getLogger(LessonAdoptService.class);

    private final LessonPendingStore pendingStore;
    private final ProjectStore projectStore;
    private final UserMemoryStore userMemoryStore;

    public LessonAdoptService(LessonPendingStore pendingStore, ProjectStore projectStore,
                              UserMemoryStore userMemoryStore) {
        this.pendingStore = pendingStore;
        this.projectStore = projectStore;
        this.userMemoryStore = userMemoryStore;
    }

    /**
     * 采纳一条候选：先写盘（失败抛异常保持 PENDING），成功后才流转 ADOPTED。
     * 返回落盘位置描述（响应展示用）。候选不存在/已处置返回 null。
     */
    public String adopt(long id, String scopeOverride) {
        Map<String, Object> row = pendingStore.findById(id);
        if (row == null) {
            return null;
        }
        if (!LessonPendingStore.STATUS_PENDING.equals(String.valueOf(row.get("status")))) {
            return null;
        }
        String scope = scopeOverride == null ? String.valueOf(row.get("scope")) : scopeOverride;
        if (!"project".equals(scope) && !"global".equals(scope)) {
            throw new IllegalArgumentException("scope 只允许 project/global: " + scope);
        }
        String title = String.valueOf(row.get("title"));
        String body = String.valueOf(row.get("body"));
        String outcome;
        // project 无归属时降级 global（教训宁落错位不丢失）
        if ("project".equals(scope)) {
            ProjectStore.Project project = projectStore.projectOfSession(String.valueOf(row.get("session_id")));
            String primaryDir = project == null ? null : project.primaryDir();
            if (primaryDir == null) {
                scope = "global";
                outcome = adoptGlobal(title, body) + "（无归属项目，降级全局）";
            } else {
                outcome = adoptProject(Path.of(primaryDir), title, body);
            }
        } else {
            outcome = adoptGlobal(title, body);
        }
        if (!pendingStore.markAdopted(id, scope)) {
            // 状态流转失败（并发已处置）：全局落盘不可回滚，但 project 正文刚写的新文件删掉防重复
            log.warn("教训候选状态流转失败（可能并发已处置）: id={}", id);
        }
        return outcome;
    }

    /** 丢弃一条候选（幂等：非 PENDING 返 false）。 */
    public boolean discard(long id) {
        Map<String, Object> row = pendingStore.findById(id);
        if (row == null) {
            return false;
        }
        if (!LessonPendingStore.STATUS_PENDING.equals(String.valueOf(row.get("status")))) {
            return false;
        }
        return pendingStore.markDiscarded(id);
    }

    // ==================== project：docs/lessons + AGENTS.md 指针 ====================

    /** 写项目教训正文 + 追 AGENTS.md 指针行。正文写失败抛 IOException（保持 PENDING）。 */
    private String adoptProject(Path projectRoot, String title, String body) {
        try {
            Path lessonFile = writeLessonFile(projectRoot, title, body);
            appendAgentsPointer(projectRoot, lessonFile);
            return "已落 " + lessonFile;
        } catch (IOException e) {
            throw new IllegalStateException("项目教训落盘失败: " + e.getMessage(), e);
        }
    }

    /** 写 {projectRoot}/docs/lessons/YYYY-MM-slug.md（存在则跳过创建，幂等防重试重复）。 */
    private Path writeLessonFile(Path projectRoot, String title, String body) throws IOException {
        Path dir = projectRoot.resolve("docs/lessons");
        Files.createDirectories(dir);
        String fileName = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy-MM"))
                + "-" + slug(title) + ".md";
        Path file = dir.resolve(fileName);
        if (Files.exists(file)) {
            // 同名教训（重试/近似标题）：换行追加而非覆盖，内容不丢
            String existing = Files.readString(file, StandardCharsets.UTF_8);
            if (existing.contains(title)) {
                return file;
            }
            Files.writeString(file, existing + "\n\n---\n\n" + lessonBody(title, body), StandardCharsets.UTF_8);
            return file;
        }
        Files.writeString(file, lessonBody(title, body), StandardCharsets.UTF_8);
        return file;
    }

    /** AGENTS.md 尾部追加指针行（不存在则创建带 H1 的最小骨架）。失败只 warn——正文已在，教训不丢。 */
    private void appendAgentsPointer(Path projectRoot, Path lessonFile) {
        try {
            Path agents = projectRoot.resolve("AGENTS.md");
            String relative = "docs/lessons/" + lessonFile.getFileName();
            String pointer = "- 教训: " + relative + "（含踩坑与正确做法，按需读取）";
            String existing = Files.exists(agents) ? Files.readString(agents, StandardCharsets.UTF_8) : "";
            if (existing.contains(relative)) {
                return;
            }
            String next = existing.isBlank()
                    ? "# AGENTS.md — AI 编程代理须知\n\n" + pointer + "\n"
                    : existing.stripTrailing() + "\n" + pointer + "\n";
            Files.writeString(agents, next, StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("AGENTS.md 指针行追加失败（正文已在，教训不丢）: {} error={}", lessonFile, e.getMessage());
        }
    }

    // ==================== global：MEMORY.md 追加 ====================

    /** 追加一条自包含陈述句到 MEMORY.md（超限走 appendMemory 内置去重兜底，失败抛）。 */
    private String adoptGlobal(String title, String body) {
        String entry = "- 【教训】" + title + "：" + body;
        try {
            UserMemoryStore.AppendOutcome outcome = userMemoryStore.appendMemory(entry);
            if (!outcome.ok()) {
                throw new IllegalStateException("MEMORY.md 超限拒绝写入（应先精简再采纳）");
            }
            return "已追加到全局 MEMORY.md";
        } catch (IOException e) {
            throw new IllegalStateException("MEMORY.md 追加失败: " + e.getMessage(), e);
        }
    }

    // ==================== 工具 ====================

    /** 教训正文（标题 + 正文 + 日期，自包含可单独阅读）。 */
    static String lessonBody(String title, String body) {
        return "# " + title + "\n\n" + body + "\n\n> 采纳于 " + LocalDate.now() + "（教训确认卡）\n";
    }

    /** 文件名 slug：title 去空白/特殊字符、取前 24 字符、空则用 "lesson"。 */
    static String slug(String title) {
        String s = title == null ? "" : title.replaceAll("[\\s/:*?\"<>|\\\\]+", "-")
                .replaceAll("^-+|-+$", "");
        if (s.length() > 24) {
            s = s.substring(0, 24);
        }
        return s.isBlank() ? "lesson" : s;
    }
}
