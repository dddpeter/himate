package top.dddpeter.himate.memory;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * 暴露给 LLM 的本机用户记忆工具：维护 ~/.himate/USER.md（用户画像）与 ~/.himate/MEMORY.md（长期记忆）。
 *
 * <p>USER.md 整体覆盖写入；MEMORY.md 默认追加，超限后提示 rewriteMemory 精简合并。
 * 与 {@link MemoryTools} 一致：失败绝不抛异常，返回可读提示。
 */
@Component
public class UserMemoryTools {

    private static final Logger log = LoggerFactory.getLogger(UserMemoryTools.class);

    private final UserMemoryStore store;

    public UserMemoryTools(UserMemoryStore store) {
        this.store = store;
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

    @Tool("向长期记忆文件（MEMORY.md）追加一条或多条记忆，用于跨会话记住用户的事实、偏好、环境与决策。"
            + "每条必须是完整自包含的陈述句；不要用它保存闲聊或临时信息。")
    public String saveMemory(@P("要追加的记忆条目，Markdown 列表项或段落") String entry) {
        if (entry == null || entry.isBlank()) {
            return "内容为空，未保存。";
        }
        try {
            UserMemoryStore.AppendOutcome outcome = store.appendMemory(entry.strip());
            if (!outcome.ok()) {
                return "MEMORY.md 已达大小上限（16KB）且自动去重后仍超限，请调用 rewriteMemory 合并去重、精简旧条目后再试。";
            }
            StringBuilder msg = new StringBuilder(outcome.autoCompacted()
                    ? "已写入长期记忆（MEMORY.md），写入前已自动合并重复条目。"
                    : "已写入长期记忆（MEMORY.md）。");
            if (outcome.usagePercent() >= UserMemoryStore.SOFT_WATERMARK_PERCENT) {
                msg.append("用量提示：MEMORY.md 已用 ").append(outcome.usagePercent())
                        .append("%（上限 16KB），建议尽快调用 rewriteMemory 合并去重、精简旧条目，"
                                + "当前仍可继续追加。");
            }
            return msg.toString();
        } catch (IOException e) {
            log.warn("saveMemory 失败: {}", e.getMessage());
            return "保存失败：" + e.getMessage();
        }
    }

    @Tool("整体重写长期记忆文件（MEMORY.md）：合并重复条目、删除过时信息后再保存。"
            + "content 必须包含所有仍有效的记忆，被省略的内容将丢失。")
    public String rewriteMemory(@P("重写后的 MEMORY.md 完整内容") String content) {
        if (content == null || content.isBlank()) {
            return "内容为空，未重写。";
        }
        if (content.getBytes(StandardCharsets.UTF_8).length > UserMemoryStore.MAX_MEMORY_BYTES) {
            return "重写内容仍超上限（16KB），请进一步精简。";
        }
        try {
            store.writeMemory(content);
            return "已重写长期记忆（MEMORY.md）。";
        } catch (IOException e) {
            log.warn("rewriteMemory 失败: {}", e.getMessage());
            return "保存失败：" + e.getMessage();
        }
    }
}
