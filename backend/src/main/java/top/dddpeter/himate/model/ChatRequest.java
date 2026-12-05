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

    /** 前端生成的用户消息 id（可选；观看端复用同一 id 保证多窗口合并去重） */
    private String clientUserMessageId;

    /** 前端生成的 assistant 消息 id（可选；用途同上） */
    private String clientAssistantId;

    /** 模型档案 id（可选；null 或未知 id 时走服务端默认模型） */
    private String modelId;

    /** 推理强度（可选；minimal/low/medium/high，空=模型默认；仅 OpenAI 兼容协议生效） */
    private String reasoningEffort;
}
