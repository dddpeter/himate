package top.dddpeter.himate.model;

import lombok.Data;

/**
 * 聊天请求。
 */
@Data
public class ChatRequest {

    /** 用户消息文本 */
    private String message;

    /** 会话 ID（可选，不传则服务端生成） */
    private String sessionId;

    /** 已上传文件的访问路径（可选，配合 /upload 使用） */
    private String filePath;

    /** 已上传文件类型：pdf / word / ppt */
    private String fileType;

    /**
     * 多附件列表（可选；单附件场景前端同时写旧 filePath/fileType 字段保证兼容）。
     * 图片走多模态 ImageContent（每张逐一 safeImagePath 校验），文档解析文本拼接走问答链路。
     */
    private java.util.List<Attachment> attachments;

    /** 单个聊天附件：服务端存储相对路径 + 类型（image / pdf / word / ppt / txt）。 */
    @Data
    public static class Attachment {
        /** 展示名（原始文件名） */
        private String name;
        /** 服务端存储相对路径（/upload 返回的 filePath） */
        private String path;
        /** 类型：image / pdf / word / ppt / txt（与 fileType 字典一致） */
        private String type;
    }

    /** 前端生成的用户消息 id（可选；观看端复用同一 id 保证多窗口合并去重） */
    private String clientUserMessageId;

    /** 前端生成的 assistant 消息 id（可选；用途同上） */
    private String clientAssistantId;

    /** 模型档案 id（可选；null 或未知 id 时走服务端默认模型） */
    private String modelId;

    /** 推理强度（可选；minimal/low/medium/high，空=模型默认；仅 OpenAI 兼容协议生效） */
    private String reasoningEffort;

    /**
     * 用户指定的技能名列表（可选；发送时在输入区主动选择）。
     * 服务端把指定技能的 SKILL.md 全文强制注入 system prompt，不依赖模型自主判断。
     */
    private java.util.List<String> skills;

    /**
     * 自动续跑段号（可选；BUDGET_EXHAUSTED 自动续跑时前端透传，>0 表示这是续跑消息）。
     * 续跑回合据此继承任务链目标（AgentTurnStore.startTurn 的 goal 继承），不重新立目标。
     */
    private Integer autoResumeSegment;

    /**
     * 自动续跑的回合锚（可选；后端在 error 载荷里下发 resumeTurnId，前端续跑时原样回传）。
     * 服务端据此精确抢占该回合的续跑权（PLAN-SUBAGENT-MVP P2-1 阶段 B）——不猜「最近终态回合」。
     * 与 resumeTurnId（断点续跑）语义不同：前者是「预算耗尽后的自动续跑」，不触发存档直派。
     */
    private String autoResumeTurnId;

    /**
     * 断点续跑的回合 id（可选；中断横幅「从断点继续」时透传）。
     * 服务端校验该回合为本会话时间窗内的 INTERRUPTED 回合后，取其任务链目标拼
     * 「继续当前任务：…」消息、按存档 family（chat/research）直派主链路——
     * 绕过意图重分类（短续跑消息会被关键词表截胡，见 e734395）。
     */
    private String resumeTurnId;

    /**
     * 对话模式（可选；ask=只答不干 / plan=只出计划 / craft=自由执行，空=沿用会话粘滞值）。
     * 显式传入时写回会话粘滞（{@code chat.mode.<sessionId>}，{@code ChatModeService}）；
     * ask/plan 档写类工具直接拒绝、生图等烧资源意图分流降级。
     */
    private String chatMode;

    /**
     * 跳过意图分类直派简单聊天链路（可选；仅服务端内部使用——定时任务 AGENT 型投递时置位，
     * 避免 cron 提示词被关键词表误路由到生图/研究等链路）。前端不应传。
     */
    private boolean forceSimpleChat;
}
