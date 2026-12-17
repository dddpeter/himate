package top.dddpeter.himate.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import top.dddpeter.himate.config.AiConfig;
import top.dddpeter.himate.config.ModelFactory;
import top.dddpeter.himate.model.ModelProfile;

import java.util.ArrayList;
import java.util.List;

/**
 * 回合结束后的「快捷提示词」推荐（LLM 单次短调用）。
 *
 * <p>设计要求（用户 2026-12-15 定，2026-12-17 更新）：推荐要么与本轮高度相关（顺势延伸的下一步），
 * 要么彻底转向另一件事；每条必须带本轮的具体对象，禁止放哪都通的模板话；
 * 条数 5、上下文截断收紧以压延迟。任何失败（默认档案缺失、调用异常、输出不可解析）
 * 一律返回空列表，前端静默不显示，绝不影响主对话。
 */
@Service
public class PromptSuggestionService {

    private static final Logger log = LoggerFactory.getLogger(PromptSuggestionService.class);
    /** 送进提示词的用户消息钳制长度。 */
    private static final int PROMPT_USER_CHARS = 800;
    /** 送进提示词的助手回复钳制长度（推荐只看要点，尾部截断不影响质量，换速度）。 */
    private static final int PROMPT_ASSISTANT_CHARS = 1000;
    /** 最多返回条数。 */
    static final int MAX_SUGGESTIONS = 5;
    /** 每条推荐的最大字数（清洗后钳制）。 */
    static final int MAX_ITEM_CHARS = 20;

    private final AiConfig aiConfig;
    private final ModelFactory modelFactory;

    public PromptSuggestionService(AiConfig aiConfig, ModelFactory modelFactory) {
        this.aiConfig = aiConfig;
        this.modelFactory = modelFactory;
    }

    /**
     * 生成快捷提示词。永不抛异常；失败或无可用档案时返回空列表。
     *
     * @param userText      本轮用户消息
     * @param assistantText 本轮助手回复
     */
    public List<String> suggest(String userText, String assistantText) {
        if (userText == null || userText.isBlank()) {
            return List.of();
        }
        ModelProfile profile = aiConfig.defaultProfile();
        if (profile == null) {
            return List.of();
        }
        try {
            // 推荐词是 20 字短句，不需要思考链：显式关掉 reasoning（同意图分类器做法），
            // 否则每回合多烧一轮 reasoning tokens + 数秒延迟。OpenAI 兼容协议生效，
            // Anthropic 分支忽略该参数（无副作用）。
            String out = modelFactory.chatModelOf(profile, "none").chat(prompt(userText, assistantText));
            return parse(out);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("快捷提示词生成失败，静默降级: {}", msg);
            return List.of();
        }
    }

    /** 组装提示词：两类推荐（延伸本轮 / 彻底转向）各给示例，强制输出纯文本列表。 */
    static String prompt(String userText, String assistantText) {
        return "根据下面这一轮对话，给出 "
                + MAX_SUGGESTIONS
                + " 条用户接下来可能想说的话（快捷提示词）。\n"
                + "两类都要有：\n"
                + "1) 延伸本轮：顺着这个话题的自然下一步（要示例、问细节、扩范围、改方案等），给 4 条；\n"
                + "2) 彻底转向：与本轮无关的另一件事，给 1 条。\n"
                + "硬约束：\n"
                + "- 每条不超过 " + MAX_ITEM_CHARS + " 个中文字；每行一条，直接输出内容本身；\n"
                + "- 每条必须带上本轮的具体对象（如「给个超时的排查命令」而非「给个排查命令」），\n"
                + "  禁止「展开讲讲」「详细说说」「还有吗」这类放哪都通用的空话；\n"
                + "- 句式多样化，别 5 条一个模子；不要编号、不要引号、不要解释、不要复述原文；\n"
                + "- 不要给「你能做什么」这类元问题。\n\n"
                + "用户：" + clip(userText, PROMPT_USER_CHARS) + "\n"
                + "助手：" + clip(assistantText, PROMPT_ASSISTANT_CHARS);
    }

    /** 解析模型输出：按行切、清前缀/标点、去重、限长、截条数。 */
    static List<String> parse(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        String s = raw.replaceAll("(?s)<think\\s*>.*?</think\\s*>", "").trim();
        int open = s.indexOf("<think");
        if (open >= 0) {
            s = s.substring(0, open).trim();
        }
        for (String line : s.split("\\r?\\n")) {
            String item = clean(line);
            if (item.isEmpty() || out.contains(item)) {
                continue;
            }
            out.add(item);
            if (out.size() >= MAX_SUGGESTIONS) {
                break;
            }
        }
        return out;
    }

    /** 单条清洗：去编号/项目符号/引号与首尾标点，超长钳制。 */
    private static String clean(String line) {
        if (line == null) {
            return "";
        }
        String s = line.trim();
        // 项目符号前缀（可重复，覆盖 "---" 这类分隔线）
        s = s.replaceAll("^[\\-*•·]+\\s*", "");
        // 数字编号前缀：数字后必须带分隔符才剥——原「\\d+ + 可选分隔符」会把
        // "3 个方案对比" 削成 "个方案对比"、"2026年趋势" 削成 "年趋势"（吃内容）
        s = s.replaceAll("^\\d+[.)、:]\\s*", "");
        s = s.replaceAll("^[\"'“”‘’《》\\[(（]+", "").replaceAll("[\"'“”‘’》\\])）。！？!?.]+$", "");
        s = s.trim();
        return s.length() > MAX_ITEM_CHARS ? s.substring(0, MAX_ITEM_CHARS) : s;
    }

    private static String clip(String s, int max) {
        return s == null || s.length() <= max ? (s == null ? "" : s) : s.substring(0, max);
    }
}
