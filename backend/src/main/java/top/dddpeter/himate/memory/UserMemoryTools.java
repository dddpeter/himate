package top.dddpeter.himate.memory;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.ProjectStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 暴露给 LLM 的记忆工具：维护 ~/.himate/USER.md（用户画像）与 MEMORY.md（长期记忆），
 * 并按会话归属自动路由项目级记忆（{项目主目录}/.agents/MEMORY.md，见 {@link ProjectMemoryStore}）。
 *
 * <p>路由规则（会话感知，@ToolMemoryId 注入 sessionId）：会话归属带主目录的项目且目录存在时，
 * saveMemory/rewriteMemory 落项目级 .agents/MEMORY.md（团队共享、随 git 走）；否则落用户级
 * ~/.himate/MEMORY.md。两个库同口径：MEMORY.md 默认追加，超限后提示重写精简。
 * 与 {@link MemoryTools} 一致：失败绝不抛异常，返回可读提示。
 */
@Component
public class UserMemoryTools {

    private static final Logger log = LoggerFactory.getLogger(UserMemoryTools.class);

    private final UserMemoryStore store;
    private final ProjectStore projects;

    public UserMemoryTools(UserMemoryStore store, ProjectStore projects) {
        this.store = store;
        this.projects = projects;
    }

    @Tool("创建或更新用户画像文件（USER.md），保存用户的称呼、职业/角色、语言与交互偏好等长期有效的信息。"
            + "首次收集到用户信息后调用；信息变化时可整体覆盖更新。content 为完整结构化的 Markdown。")
    public String saveUserProfile(@P("用户画像 Markdown 全文") String content) {
        if (content == null || content.isBlank()) {
            return "内容为空，未保存。";
        }
        if (content.getBytes(StandardCharsets.UTF_8).length > UserMemoryStore.MAX_USER_BYTES) {
            return "用户画像过长（上限 8KB），请精简后重试。";
        }
        try {
            store.writeUser(content);
            return "已保存用户画像（USER.md）。";
        } catch (IOException e) {
            log.warn("saveUserProfile 失败: {}", e.getMessage());
            return "保存失败：" + e.getMessage();
        }
    }

    @Tool("向长期记忆追加一条或多条记忆，用于跨会话记住事实、偏好、环境与决策。"
            + "会话归属项目时自动写入项目级记忆（{项目}/.agents/MEMORY.md，项目团队共享、随 git 管理），"
            + "否则写入用户级 ~/.himate/MEMORY.md（个人长期记忆）。"
            + "写入前先过四问：①未来是否还有同类场景？②届时凭常识或少量探测能否低成本重建？能则不写；"
            + "③剥离本次特例（排查经过/单次样本/临时值），只留换个对象仍成立的不变量；"
            + "④能否吞并替换旧条目？写完变长说明在记流水账。"
            + "每条必须是完整自包含的陈述句；不要用它保存闲聊或临时信息。")
    public String saveMemory(@P("要追加的记忆条目，Markdown 列表项或段落") String entry,
                             @ToolMemoryId Object memoryId) {
        if (entry == null || entry.isBlank()) {
            return "内容为空，未保存。";
        }
        ProjectMemoryStore projectMemory = projectMemoryFor(memoryId);
        try {
            if (projectMemory != null) {
                return appendProject(projectMemory, entry.strip());
            }
            UserMemoryStore.AppendOutcome outcome = store.appendMemory(entry.strip());
            if (!outcome.ok()) {
                return "MEMORY.md 已达大小上限（16KB）且自动去重后仍超限，请调用 rewriteMemory 合并去重、精简旧条目后再试。";
            }
            StringBuilder msg = new StringBuilder(outcome.autoCompacted()
                    ? "已写入长期记忆（MEMORY.md），写入前已自动合并重复条目。"
                    : "已写入长期记忆（MEMORY.md）。");
            appendUsageHint(msg, outcome.usagePercent());
            return msg.toString();
        } catch (IOException e) {
            log.warn("saveMemory 失败: {}", e.getMessage());
            return "保存失败：" + e.getMessage();
        }
    }

    /** 项目会话写入路径：追加到 {项目}/.agents/MEMORY.md，返回文案指明落点。 */
    private String appendProject(ProjectMemoryStore pm, String entry) throws IOException {
        UserMemoryStore.AppendOutcome outcome = pm.append(entry);
        if (!outcome.ok()) {
            return "项目记忆（" + pm.memoryPath() + "）已达大小上限（16KB）且自动去重后仍超限，"
                    + "请调用 rewriteMemory 合并去重、精简旧条目后再试。";
        }
        StringBuilder msg = new StringBuilder(outcome.autoCompacted()
                ? "已写入项目记忆（" + pm.memoryPath() + "），写入前已自动合并重复条目。"
                : "已写入项目记忆（" + pm.memoryPath() + "）。");
        appendUsageHint(msg, outcome.usagePercent());
        return msg.toString();
    }

    private static void appendUsageHint(StringBuilder msg, int usagePercent) {
        if (usagePercent >= ProjectMemoryStore.SOFT_WATERMARK_PERCENT) {
            msg.append("用量提示：记忆文件已用 ").append(usagePercent)
                    .append("%（上限 16KB），建议尽快调用 rewriteMemory 合并去重、精简旧条目，"
                            + "当前仍可继续追加。");
        }
    }

    @Tool("整体重写记忆文件：合并重复条目、删除过时信息后再保存。"
            + "路由与 saveMemory 一致：项目会话重写 {项目}/.agents/MEMORY.md，否则重写 ~/.himate/MEMORY.md。"
            + "content 必须包含所有仍有效的记忆，被省略的内容将丢失。")
    public String rewriteMemory(@P("重写后的记忆文件完整内容") String content,
                                @ToolMemoryId Object memoryId) {
        if (content == null || content.isBlank()) {
            return "内容为空，未重写。";
        }
        if (content.getBytes(StandardCharsets.UTF_8).length > UserMemoryStore.MAX_MEMORY_BYTES) {
            return "重写内容仍超上限（16KB），请进一步精简。";
        }
        ProjectMemoryStore projectMemory = projectMemoryFor(memoryId);
        try {
            if (projectMemory != null) {
                projectMemory.write(content);
                return "已重写项目记忆（" + projectMemory.memoryPath() + "）。";
            }
            store.writeMemory(content);
            return "已重写长期记忆（MEMORY.md）。";
        } catch (IOException e) {
            log.warn("rewriteMemory 失败: {}", e.getMessage());
            return "保存失败：" + e.getMessage();
        }
    }

    @Tool("读取当前会话所属项目的项目级记忆（{项目}/.agents/MEMORY.md，项目团队共享）。"
            + "当需要回顾本项目的历史决策、环境约定、踩坑记录时调用；未归属项目时返回提示。")
    public String recallProjectMemory(@ToolMemoryId Object memoryId) {
        ProjectMemoryStore projectMemory = projectMemoryFor(memoryId);
        if (projectMemory == null) {
            return "当前会话未归属项目（或项目目录不存在），无项目记忆可读取。";
        }
        var memories = projectMemory.readAll();
        if (memories.isEmpty()) {
            return "尚无项目记忆（" + projectMemory.memoryPath().getParent() + " 下无 .md 记忆文件）。";
        }
        // 多文件聚合返回：MEMORY.md 与团队手动维护的主题拆分文件一并可见
        StringBuilder sb = new StringBuilder();
        memories.forEach((name, content) -> sb.append("--- ").append(name).append(" ---\n")
                .append(content).append("\n\n"));
        return sb.toString().stripTrailing();
    }

    /**
     * 会话 → 项目级记忆仓库解析；不可路由（无会话/纯分组项目/主目录不存在）返回 null，
     * 由调用方回落用户级。项目目录必须真实存在才写项目级——目录被删时自动建树会产生幽灵目录。
     */
    private ProjectMemoryStore projectMemoryFor(Object memoryId) {
        if (memoryId == null) {
            return null;
        }
        try {
            ProjectStore.Project project = projects.projectOfSession(memoryId.toString());
            String dir = project == null ? null : project.primaryDir();
            if (dir == null || dir.isBlank()) {
                return null;
            }
            Path root = Path.of(dir);
            return Files.isDirectory(root) ? new ProjectMemoryStore(root) : null;
        } catch (Exception e) {
            log.debug("项目记忆路由解析失败（回落用户级）: memoryId={} error={}", memoryId, e.getMessage());
            return null;
        }
    }
}
