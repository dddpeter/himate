package top.dddpeter.himate.slash;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;

/**
 * 斜杠命令目录（PLAN-CAPABILITY-UPGRADES 七）：元数据驱动，前端只渲染菜单、按
 * {@code clientAction} 分发——新增命令零前端改动（渲染通用，动作处理加一个 case）。
 *
 * <p>与提示词模板的关系：模板走 {@code /prompt-templates} 体系（用户可编辑），斜杠命令是
 * 静态动作目录，两者在输入框的 "/" 菜单里并列展示。origins 预留 im/cli 复用（渠道规划）。
 */
@Component
public class SlashCommandCatalog {

    /** 客户端动作类型：前端本地处理，不发 LLM。 */
    public enum ClientAction {
        /** 无本地动作（命令由服务端语义承接；预留） */
        NONE,
        /** 新建会话 */
        NEW_CHAT,
        /** 停止当前流 */
        CANCEL_STREAM,
        /** 设置会话对话模式（arg=ask/plan/craft） */
        SET_CHAT_MODE,
        /** 打开设置抽屉 */
        OPEN_SETTINGS,
        /** 打开提示词模板选择器 */
        OPEN_TEMPLATES,
        /** 打开场景中心 */
        OPEN_SCENES,
    }

    /** 一条命令的元数据（字段对齐 Octop SlashCommandOut 的最小有用集）。 */
    public record SlashCommand(
            String name,
            /** 展示形（带斜杠） */
            String command,
            String label,
            String description,
            /** 分类：core / session / mode / system */
            String category,
            String icon,
            ClientAction clientAction,
            /** 动作参数（如 SET_CHAT_MODE 的目标模式） */
            String arg) {

        public String key() {
            return name.toLowerCase(Locale.ROOT);
        }
    }

    private final List<SlashCommand> commands = List.of(
            new SlashCommand("new", "/new", "新会话", "开一个新的聊天会话", "session", "＋",
                    ClientAction.NEW_CHAT, null),
            new SlashCommand("stop", "/stop", "停止", "停止当前正在生成的回复", "core", "■",
                    ClientAction.CANCEL_STREAM, null),
            new SlashCommand("ask", "/ask", "只答不干", "切到只读模式：只回答问题，不执行写操作", "mode", "💬",
                    ClientAction.SET_CHAT_MODE, "ask"),
            new SlashCommand("plan", "/plan", "只出计划", "切到规划模式：先给执行计划，确认后再动手", "mode", "📋",
                    ClientAction.SET_CHAT_MODE, "plan"),
            new SlashCommand("craft", "/craft", "自由执行", "切回默认模式：可执行命令、写文件、生成媒体", "mode", "⚡",
                    ClientAction.SET_CHAT_MODE, "craft"),
            new SlashCommand("templates", "/templates", "提示词模板", "打开模板库选择一条模板", "system", "📄",
                    ClientAction.OPEN_TEMPLATES, null),
            new SlashCommand("scenes", "/scenes", "场景中心", "打开场景中心页面", "system", "🧩",
                    ClientAction.OPEN_SCENES, null),
            new SlashCommand("settings", "/settings", "设置", "打开设置抽屉", "system", "⚙",
                    ClientAction.OPEN_SETTINGS, null));

    /** 全量目录（origins 过滤预留：一期所有命令对 ui 可见）。 */
    public List<SlashCommand> list(String origin) {
        return commands;
    }

    /** 按名称前缀过滤（菜单联想用）；name/command 都参与匹配。 */
    public List<SlashCommand> filter(String prefix) {
        if (prefix == null || prefix.isBlank()) {
            return commands;
        }
        String p = prefix.trim().toLowerCase(Locale.ROOT).startsWith("/")
                ? prefix.trim().toLowerCase(Locale.ROOT)
                : "/" + prefix.trim().toLowerCase(Locale.ROOT);
        return commands.stream()
                .filter(c -> c.command().startsWith(p) || c.key().startsWith(p.substring(1)))
                .toList();
    }
}
