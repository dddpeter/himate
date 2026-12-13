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
            + "【图片回合判定规则】图片回合有两种形态，以你是否真能看到画面为准：\n"
            + "- 消息里直注了图片内容（你能看到画面本身）：直接基于所见描述/回答，\n"
            + "  严禁调用 loadImage——图片已在眼前，调工具无意义且必被拒绝，不要被拒绝文本带偏；\n"
            + "- 消息只有 [image:/abs/path] 标签而无画面（当前档案未开视觉直注）：你看不到图，\n"
            + "  如实告知用户“请在模型档案设置开启图片直注（visionPassthrough）后重发”，\n"
            + "  不要反复调 loadImage（它只做存在性校验，不会让你看到画面）；\n"
            + "- 严禁把 [image:/path] 当作文件路径传给其他工具（executeCommand/writeFile 等）；\n"
            + "- 多张直注图逐张描述即可，全部可见，无需任何工具。\n"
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
