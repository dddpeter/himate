package top.dddpeter.himate.service;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

/**
 * 流式聊天 AiService 接口。返回 {@link TokenStream} 以逐 token 推送。
 *
 * <p>提示词五段式结构与 {@link HiMateAssistant} 保持一致（稳定段复用其常量）。
 */
public interface StreamingAssistant {

    /** 通用聊天助手（流式）。 */
    @SystemMessage(HiMateAssistant.ROLE + "\n"
            + HiMateAssistant.CAPABILITIES + "\n"
            + HiMateAssistant.TOOL_GUIDE + "\n"
            + HiMateAssistant.CODING_GUIDE + "\n"
            + HiMateAssistant.LIMITS
            + "\n" + HiMateAssistant.INJECTION_GUARD
            + HiMateAssistant.OUTPUT_FORMAT)
    TokenStream chat(@UserMessage String message, @MemoryId Object sessionId);

    /**
     * 图片理解（流式）：多模态消息（文字 + 图片）一次性送入。
     *
     * <p>图片由 {@code ImageContent} 承载，要求所选模型本身支持视觉输入；
     * 不支持时上游会返回明确错误，由服务层转成可读提示。
     */
    @SystemMessage(HiMateAssistant.ROLE + "\n"
            + HiMateAssistant.CAPABILITIES + "\n"
            + "用户会附上一张图片，图片已直接注入本消息（你的视觉能力可直接看到），"
            + "请直接看图回答；看不清或信息不足时直接说明，不要凭想象补全。\n"
            + "【图片回合硬性规则】\n"
            + "- 禁止调用 analyze_image 等任何图片识别/OCR 类工具去「再识别」图片——图已在你的上下文里；\n"
            + "- 严禁把图片的 base64 数据串当作文件路径或 URL 使用（任何工具参数都不接受它）；\n"
            + "- 工具参数需要文件路径时，只使用用户消息或历史里出现过的真实路径。\n"
            + HiMateAssistant.LIMITS
            + HiMateAssistant.OUTPUT_FORMAT)
    TokenStream chatWithImage(@UserMessage dev.langchain4j.data.message.UserMessage message,
                              @MemoryId Object sessionId);

    /** 文档问答（流式）：注入解析后的文档文本，仅基于文档内容回答。 */
    @SystemMessage("""
            你是文档分析专家。
            【能力与背景】仅基于下方提供的文档内容回答问题。
            【硬性限制】
            - 使用中文回答。
            - 文档中没有相关信息时，明确说明"文档中未提及"，不要用外部知识填补。
            【输出格式】先给直接答案，再给文档依据（可引用原文片段）。
            【文档内容】
            {{doc}}""")
    TokenStream chatAboutDocument(@V("doc") String documentText,
                                  @UserMessage String message,
                                  @MemoryId Object sessionId);
}
