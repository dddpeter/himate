package top.dddpeter.himate.templates;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 提示词模板存取（~/.himate/prompt-templates.json）。
 *
 * <p>只持久化用户增量：自定义模板、对内置模板的覆盖（按 id 匹配）、隐藏标记
 * （{id, hidden:true} 表示把某内置模板移出模板库）。内置模板定义在前端
 * （frontend/src/templates/builtinTemplates.ts），后端不感知其内容。
 *
 * <p>目录解析与 {@code top.dddpeter.himate.memory.UserMemoryStore} 同款：
 * {@code himate.memory-dir}（支持 ~ 前缀）覆盖，默认 {@code ~/.himate}。
 * 写入为临时文件 + 原子替换；损坏文件改名 {@code .corrupt-<时间戳>} 备份后按空处理，
 * 避免一次脏读毁掉唯一副本。PUT 为整体覆盖写（前端保存中禁写入口来串行化，无合并语义）。
 */
@Component
public class PromptTemplateStore {

    private static final Logger log = LoggerFactory.getLogger(PromptTemplateStore.class);

    /** 条数上限（防误传超大列表撑爆文件）。 */
    public static final int MAX_COUNT = 500;
    /** 单条字段长度上限（字符数，中文按字算）。 */
    public static final int MAX_ID_CHARS = 100;
    public static final int MAX_ICON_CHARS = 16;
    public static final int MAX_TITLE_CHARS = 120;
    public static final int MAX_DESC_CHARS = 200;
    public static final int MAX_PROMPT_CHARS = 16000;

    /** 单条持久化条目：完整模板（自定义或内置覆盖）或隐藏标记（仅 id + hidden）。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record StoredTemplate(String id, String icon, String title, String desc, String prompt, boolean hidden) {
    }

    /** 落盘文件结构。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record TemplateFile(int version, List<StoredTemplate> templates) {
    }

    private static final String FILE_NAME = "prompt-templates.json";

    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper();

    @Autowired
    public PromptTemplateStore(Environment env) {
        this(resolveFile(env));
    }

    /** 测试与内聚构造：显式指定落盘文件路径。 */
    PromptTemplateStore(Path file) {
        this.file = file;
    }

    private static Path resolveFile(Environment env) {
        String configured = env.getProperty("himate.memory-dir");
        String home = System.getProperty("user.home");
        Path baseDir;
        if (configured == null || configured.isBlank()) {
            baseDir = Path.of(home, ".himate");
        } else {
            baseDir = configured.startsWith("~")
                    ? Path.of(home, configured.substring(1)) : Path.of(configured.trim());
        }
        return baseDir.resolve(FILE_NAME);
    }

    public Path filePath() {
        return file;
    }

    /** 读取全部用户增量；文件缺失或损坏时返回空列表（损坏文件先备份，不覆盖唯一副本）。 */
    public synchronized List<StoredTemplate> load() {
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        try {
            TemplateFile parsed = mapper.readValue(Files.readString(file, StandardCharsets.UTF_8), TemplateFile.class);
            return parsed.templates() == null ? List.of() : List.copyOf(parsed.templates());
        } catch (Exception e) {
            log.warn("模板文件读取失败，已备份损坏文件并按空处理: {} - {}", file, e.getMessage());
            quarantine();
            return List.of();
        }
    }

    /** 覆盖写全部用户增量（临时文件 + 原子替换，磁盘满/中断不留半截 JSON）。 */
    public synchronized void save(List<StoredTemplate> templates) throws IOException {
        List<StoredTemplate> safe = templates == null ? List.of() : templates;
        String json = mapper.writeValueAsString(new TemplateFile(1, safe));
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception atomicUnsupported) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // 清理失败不影响主错误上报
            }
            throw e;
        }
        log.info("提示词模板已写入: {}（{} 条）", file, safe.size());
    }

    /**
     * 校验并规范化待保存列表（参照 picoclaw prompt-templates 语义）：
     * 全字段 trim；隐藏标记压成 {id, hidden:true}；完整条目 title/prompt 必填；
     * id 唯一且各字段限长。违规抛 {@link IllegalArgumentException}（中文原因，控制器转为 ok:false）。
     */
    public List<StoredTemplate> normalize(List<StoredTemplate> templates) {
        if (templates != null && templates.size() > MAX_COUNT) {
            throw new IllegalArgumentException("模板条数过多：" + templates.size() + "（上限 " + MAX_COUNT + "）");
        }
        Set<String> seen = new HashSet<>();
        List<StoredTemplate> out = new ArrayList<>();
        int index = 0;
        for (StoredTemplate tpl : templates == null ? List.<StoredTemplate>of() : templates) {
            String id = trim(tpl == null ? null : tpl.id());
            if (id.isEmpty()) {
                throw new IllegalArgumentException("templates[" + index + "]: id 不能为空");
            }
            if (id.length() > MAX_ID_CHARS) {
                throw new IllegalArgumentException(
                "templates[" + index + "] (" + id + "): id 超长（上限 " + MAX_ID_CHARS + " 字符）");
            }
            if (!seen.add(id)) {
                throw new IllegalArgumentException("templates[" + index + "]: id 重复 " + id);
            }
            if (tpl.hidden()) {
                out.add(new StoredTemplate(id, null, null, null, null, true));
                index++;
                continue;
            }
            String icon = trim(tpl.icon());
            String title = trim(tpl.title());
            String desc = trim(tpl.desc());
            String prompt = trim(tpl.prompt());
            if (title.isEmpty()) {
                throw new IllegalArgumentException("templates[" + index + "] (" + id + "): 标题不能为空");
            }
            if (prompt.isEmpty()) {
                throw new IllegalArgumentException("templates[" + index + "] (" + id + "): 提示词不能为空");
            }
            checkLength("icon", id, icon, MAX_ICON_CHARS, index);
            checkLength("title", id, title, MAX_TITLE_CHARS, index);
            checkLength("desc", id, desc, MAX_DESC_CHARS, index);
            checkLength("prompt", id, prompt, MAX_PROMPT_CHARS, index);
            out.add(new StoredTemplate(id, icon, title, desc, prompt, false));
            index++;
        }
        return out;
    }

    private static void checkLength(String field, String id, String value, int max, int index) {
        if (value.length() > max) {
            throw new IllegalArgumentException(
                    "templates[" + index + "] (" + id + "): " + field + " 超长（上限 " + max + " 字符）");
        }
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    /** 把损坏文件改名为 {@code .corrupt-<时间戳>}，保留现场供人工恢复。 */
    private void quarantine() {
        Path backup = file.resolveSibling(file.getFileName() + ".corrupt-" + System.currentTimeMillis());
        try {
            Files.move(file, backup, StandardCopyOption.REPLACE_EXISTING);
            log.warn("损坏的模板文件已备份: {} → {}", file, backup);
        } catch (IOException e) {
            log.error("损坏的模板文件备份失败（原文件保留）: {} - {}", file, e.getMessage());
        }
    }
}
