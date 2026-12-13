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
    @SystemMessage(HiMateAssistant.ROLE + "\n" + HiMateAssistant.CAPABILITIES + "\n"
            + HiMateAssistant.ATTACHMENT_GUIDE + "\n" + HiMateAssistant.TOOL_GUIDE + "\n"
            + HiMateAssistant.CODING_GUIDE + "\n" + HiMateAssistant.LIMITS + "\n"
            + HiMateAssistant.INJECTION_GUARD + HiMateAssistant.OUTPUT_FORMAT)
    TokenStream chat(@UserMessage String message, @MemoryId Object sessionId);

    /**
     * 图片理解（流式）：contents 含用户文本（含 [image:/abs/path] 路径标签）+ ImageContent 直注 part。
     *
     * <p>参数类型必须保持 {@code List<Content>}（2026-12-13 实证根因）：1.18.0 DefaultAiServices 对
     * 带 {@code @UserMessage} 的非 Content/List&lt;Content&gt; 参数一律 toString() 压成文本模板——
     * 曾用 UserMessage 类型导致整条消息压平成单 TextContent（base64 全文按文本计价 51.7 万 token、
     * 记忆里无 image part 致 stripImageParts 永远扫不到）。{@code List<Content>} 走
     * prepareUserMessage 的 isListOfContents 分支，多模态 contents 原样进 ChatRequest。
     */
    @SystemMessage(HiMateAssistant.ROLE + "\n"
            + HiMateAssistant.CAPABILITIES + "\n"
            + "用户消息里会出现 [image:/abs/path] 标签，表示用户上传了一张图片在本地存储。\n"
            + "需要看图时调用 loadImage 工具（传入路径标签里的完整路径），它会返回 base64 data URL；\n"
            + "返回值作为工具结果进入上下文，你拿到 data URL 即可直接看到图片内容。\n"
            + "【图片回合硬性规则】\n"
            + "- 看到 [image:/path] 标签但不需要看图（用户只是提及）时，不要调用 loadImage；\n"
            + "- 严禁把 [image:/path] 当作文件路径传给其他工具（executeCommand/writeFile 等）；\n"
            + "- 每次只调 loadImage 看需要的那张图，多张图按需逐一调，不要一次性全读；\n"
            + "- loadImage 返回 data URL 后，直接基于返回的 base64 数据描述图片即可。\n"
            + HiMateAssistant.ATTACHMENT_GUIDE + "\n"
            + HiMateAssistant.TOOL_GUIDE + "\n"
            + HiMateAssistant.LIMITS
            + HiMateAssistant.OUTPUT_FORMAT)
    TokenStream chatWithImage(@UserMessage java.util.List<dev.langchain4j.data.message.Content> contents,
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
