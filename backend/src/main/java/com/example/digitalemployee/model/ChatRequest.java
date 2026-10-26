package com.example.digitalemployee.model;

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
}
