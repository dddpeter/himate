package com.example.digitalemployee.service;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

/**
 * 流式聊天 AiService 接口。返回 {@link TokenStream} 以逐 token 推送。
 */
public interface StreamingAssistant {

    String MEMORY_GUIDE = "你可以使用共享记忆工具：需要历史上下文（过往记录、团队偏好、部署环境、历史决策）时"
            + "调用 recallSharedMemory 检索；用户明确要求记住某信息或信息具备长期价值时调用 saveSharedMemory 保存。";

    @SystemMessage("你是一名专业的数字员工助手，友好、准确、简洁地回答用户问题。"
            + "必要时使用工具完成任务。" + MEMORY_GUIDE + "使用中文回答。")
    TokenStream chat(@UserMessage String message, @MemoryId Object sessionId);

    /** 文档问答（流式）：注入解析后的文档文本，仅基于文档内容回答。 */
    @SystemMessage("你是文档分析专家。请仅基于下面提供的文档内容回答问题，"
            + "如果文档中没有相关信息，请明确说明。"
            + "\n\n【文档内容】\n{{doc}}")
    TokenStream chatAboutDocument(@V("doc") String documentText,
                                  @UserMessage String message,
                                  @MemoryId Object sessionId);
}
