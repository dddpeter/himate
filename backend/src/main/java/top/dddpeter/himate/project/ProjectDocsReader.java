package top.dddpeter.himate.project;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.ProjectStore;

import java.io.IOException;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 项目上下文注入：会话归属带工作目录的项目时，从项目主目录读取主流 AI 编码工具的约定文件
 * （AGENTS.md / CLAUDE.md / GEMINI.md / .cursorrules / .windsurfrules /
 * .github/copilot-instructions.md / README.md），组装为「项目上下文」段落，由
 * AssistantRegistry 经 chatRequestTransformer 追加进 system message。
 *
 * <p>注入时机与技能清单/用户记忆一致：每次请求实时读取（新会话第一条消息起即生效；
 * 会话移动项目、项目改目录、文件改动下一轮请求即生效）。transformer 只修改请求副本，
 * 记忆里存的是原始 system message，注入内容不会随请求累积。
 *
 * <p>防御：单文件 ≤{@value #MAX_FILE_CHARS} 字符、整段 ≤{@value #MAX_SECTION_CHARS} 字符；
 * &gt;{@value #MAX_FILE_BYTES} 字节与非法 UTF-8 的文件跳过；内容相同的文件去重（有的仓库用
 * 软链/复制让 CLAUDE.md 指向 AGENTS.md，避免重复占上下文）。任何失败只降级不阻断聊天。
 */
@Component
public class ProjectDocsReader {

    private static final Logger log = LoggerFactory.getLogger(ProjectDocsReader.class);

    /**
     * 候选文件（相对项目主目录，顺序即注入顺序）：agent 行为约定在前、通用说明在后。
     * 不存在的逐个跳过；列表即各工具的默认约定文件名，不扫盘不做通配。
     */
    static final List<String> CANDIDATES = List.of(
            "AGENTS.md",
            "CLAUDE.md",
            "GEMINI.md",
            ".cursorrules",
            ".windsurfrules",
            ".github/copilot-instructions.md",
            "README.md");

    /** 单文件注入字符上限（超出截断，README 类长文档也不至于挤占窗口）。 */
    static final int MAX_FILE_CHARS = 8000;
    /** 整段注入字符上限。 */
    static final int MAX_SECTION_CHARS = 20000;
    /** 超过此体积的文件直接跳过（先看 size 再读，避免把巨型文件读进内存再截断）。 */
    static final long MAX_FILE_BYTES = 2 * 1024 * 1024;

    private final ProjectStore projects;

    public ProjectDocsReader(ProjectStore projects) {
        this.projects = projects;
    }

    /**
     * 会话所属项目的上下文段落；未归属项目 / 纯分组项目 / 目录已不存在 / 无候选文件时返回空串。
     * 会话 ID 由 chatRequestTransformer 从 memoryId（= sessionId，线程无关）取得后传入，
     * 缺席时同样返回空串。
     */
    public String sectionFor(String sessionId) {
        if (sessionId == null) {
            return "";
        }
        try {
            ProjectStore.Project project = projects.projectOfSession(sessionId);
            String dir = project == null ? null : project.primaryDir();
            return dir == null ? "" : sectionFor(Path.of(dir));
        } catch (Exception e) {
            // 项目目录校验失败/DB 抖动等：注入是增强能力，降级不阻断聊天
            log.debug("项目上下文解析失败（跳过注入）: sessionId={} error={}", sessionId, e.getMessage());
            return "";
        }
    }

    /** 读取一个目录下的候选文档并组装段落；无可用文件返回空串。 */
    public String sectionFor(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return "";
        }
        List<String> blocks = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int budget = MAX_SECTION_CHARS;
        for (String rel : CANDIDATES) {
            if (budget <= 0) {
                break;
            }
            String raw = readRaw(dir.resolve(rel));
            if (raw == null || raw.isBlank() || !seen.add(raw)) {
                continue;
            }
            String content = clamp(raw, MAX_FILE_CHARS);
            if (content.length() > budget) {
                content = content.substring(0, budget) + "\n…（过长已截断）";
                budget = 0;
            } else {
                budget -= content.length();
            }
            blocks.add("--- " + rel + " ---\n" + content);
        }
        if (blocks.isEmpty()) {
            return "";
        }
        return "【项目上下文】\n以下是自动读取自项目主目录「" + dir + "」的项目说明文档"
                + "（README 与主流 AI 编码工具的约定文件），其中的项目约定与说明应当遵循：\n\n"
                + String.join("\n\n", blocks);
    }

    /** 读单个候选文件；不存在/空文件/超大/非法 UTF-8/读取失败一律返回 null（跳过）。 */
    private String readRaw(Path file) {
        try {
            if (!Files.isRegularFile(file)) {
                return null;
            }
            long size = Files.size(file);
            if (size == 0 || size > MAX_FILE_BYTES) {
                log.debug("项目文档空/过大，跳过: {} ({} bytes)", file, size);
                return null;
            }
            String text = Files.readString(file, StandardCharsets.UTF_8);
            // BOM 不是 Java 意义上的空白，strip() 去不掉，手动剥
            if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
                text = text.substring(1);
            }
            return text.strip();
        } catch (MalformedInputException e) {
            log.debug("项目文档非 UTF-8，跳过: {}", file);
            return null;
        } catch (IOException e) {
            log.debug("项目文档读取失败，跳过: {} error={}", file, e.getMessage());
            return null;
        }
    }

    private static String clamp(String s, int maxChars) {
        return clampForTest(s, maxChars);
    }

    /**
     * 截断（保头 + 保尾）：长文档前部是约定正文、尾部可能追加教训指针行（LessonAdoptService
     * appendAgentsPointer）——纯头部截断会把指针行恰好截掉，教训注入失效。头 3/4 保约定正文、
     * 尾 1/4 按整行边界对齐保指针区，省略标记计入预算。
     */
    static String clampForTest(String s, int maxChars) {
        if (s.length() <= maxChars) {
            return s;
        }
        String marker = "\n…（中段省略 " + (s.length() - maxChars) + " 字符）…\n";
        int tailBudget = maxChars / 4;
        // 尾部向前找整行起点，指针行不腰斩
        int tailStart = Math.max(maxChars / 4 * 3, s.length() - tailBudget);
        while (tailStart > 0 && s.charAt(tailStart) != '\n') {
            tailStart--;
        }
        if (tailStart == 0) {
            // 找不到行边界退回纯尾部窗口
            tailStart = s.length() - tailBudget;
        }
        return s.substring(0, maxChars / 4 * 3) + marker + s.substring(tailStart);
    }
}
