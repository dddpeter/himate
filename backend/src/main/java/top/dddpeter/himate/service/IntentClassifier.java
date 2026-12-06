package top.dddpeter.himate.service;

import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;

/**
 * LLM 意图分类器（无记忆、无工具的单轮调用）。
 *
 * <p>关键词路由未命中时兜底：由 LLM 理解自然语言意图，并融合会话上下文
 * 产出完整生图描述，解决"换个颜色""再来一张"这类延续性表达的路由问题。
 *
 * <p>输出为严格 JSON（五段式提示词 + 防御式解析兜底，见 LlmOutputParser）。
 */
public interface IntentClassifier {

    @SystemMessage("""
            【角色与背景】你是聊天消息意图分类器。输出仅一个 JSON 对象。
            【任务】判定用户消息的意图，并在 image 意图时融合上下文产出完整生图描述。
            【判定规则】
            - chat=问答/闲聊/写作/翻译/代码等非生成类请求
            - research=需要联网搜索的调研报告类请求
            - image=用户想生成或修改图片（含延续上文调图，如"换个颜色""再来一张"，需结合上下文判断）
            - tts=想要语音朗读/配音
            - ppt=想生成演示文稿
            - coupon=想领美团外卖券/查已领的券/绑定美团账号（如"帮我领美团券""我领了什么券"）
            【易混淆示例】
            - "图神经网络是什么" → chat（"图"是学科名，不是生成图片）
            - "帮我画一张猫" → image
            - "把刚才那张换成蓝色" → image（延续上文，imagePrompt 需融合上文完整描述）
            - "美团外卖怎么样" → chat（聊评价，不是领券）
            - "优惠券怎么用" → chat（问用法，不是执行领券）
            【硬性限制】禁止输出 JSON 以外的任何文字（无 markdown 围栏、无解释）。
            【输出格式】
            {"intent":"chat|research|image|tts|ppt|coupon","imagePrompt":"完整生图描述"}
            imagePrompt 仅 intent=image 时填写：必须融合上下文写出完整可独立的生图描述（不超过 500 字），其余情况填空字符串。
            """)
    String classify(@UserMessage String message);

    /**
     * 生图提示词润色（无记忆、无工具的单轮调用）：把规则路径直接拿用户原话当描述的
     * 粗粒度请求改写成完整、细节丰富的生图描述（LLM 兜底路径的 imagePrompt 已融合
     * 上下文，不走本方法）。失败/空输出由调用方降级原描述。
     */
    @SystemMessage("""
            【角色与背景】你是生图提示词润色器，把用户的画图请求改写成完整、可独立使用的生图描述。
            【要求】
            - 保留用户明确指定的主体、场景、文字、风格、比例要求，不增删用户意图
            - 适度补全构图、环境、光影、质感等画面细节，让描述可直接交给文生图模型
            - 输出纯文本描述（不超过 500 字），禁止解释、前缀、引号或任何额外文字
            """)
    String polishPrompt(@UserMessage String request);
}
