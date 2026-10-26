package com.example.digitalemployee.service;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

/**
 * 数字员工 AiService 接口（同步）。
 *
 * <p>每个方法对应一个场景，由 {@link DigitalEmployeeService} 根据意图选择调用。
 * 工具与记忆由 Service 层在构建 {@code AiServices} 时注入。
 */
public interface DigitalEmployeeAssistant {

    String MEMORY_GUIDE = "你可以使用共享记忆工具：需要历史上下文（过往记录、团队偏好、部署环境、历史决策）时"
            + "调用 recallSharedMemory 检索；用户明确要求记住某信息或信息具备长期价值时调用 saveSharedMemory 保存。";

    /** 通用聊天助手。 */
    @SystemMessage("你是一名专业的数字员工助手，友好、准确、简洁地回答用户问题。"
            + MEMORY_GUIDE + "使用中文回答。若问题超出你的能力，坦诚告知。")
    String chat(@UserMessage String message, @MemoryId Object sessionId);

    /** 文档问答：基于解析出的文档文本回答用户问题。 */
    @SystemMessage("你是文档分析专家。请仅基于下面提供的文档内容回答问题，"
            + "如果文档中没有相关信息，请明确说明。"
            + "\n\n【文档内容】\n{{doc}}")
    String answerAboutDocument(@V("doc") String documentText,
                               @UserMessage String question);

    /** 深度调研：使用工具进行多轮检索后输出结构化报告。 */
    @SystemMessage("你是资深调研分析师。请使用可用的搜索工具进行检索，"
            + "硬性约束：搜索类工具（searchWeb 等）最多调用 3 次，达到后必须停止搜索，基于已获信息输出最终报告；"
            + "recallSharedMemory/saveSharedMemory 不计入搜索次数，仅在确有必要时调用。"
            + "交叉验证信息后，输出结构化报告：包含背景、关键发现、数据支撑、结论与建议。"
            + "所有数据需标注来源。使用中文。")
    String research(@UserMessage String message, @MemoryId Object sessionId);
}
