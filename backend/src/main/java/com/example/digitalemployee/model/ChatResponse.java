package com.example.digitalemployee.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 聊天响应。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ChatResponse {

    /** 响应类型：text（默认）/ error */
    private String type;

    /** 回答内容（文本） */
    private String content;

    /** 媒体文件 URL（生成图片/音频/PPT 时） */
    private String fileUrl;

    /** 媒体类型：image / audio / ppt */
    private String mediaType;

    /** 会话 ID */
    private String sessionId;

    public static ChatResponse text(String content, String sessionId) {
        return ChatResponse.builder()
                .type("text")
                .content(content)
                .sessionId(sessionId)
                .build();
    }

    public static ChatResponse error(String message, String sessionId) {
        return ChatResponse.builder()
                .type("error")
                .content(message)
                .sessionId(sessionId)
                .build();
    }
}
