package top.dddpeter.himate.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import top.dddpeter.himate.config.AiConfig;
import top.dddpeter.himate.config.ModelFactory;
import top.dddpeter.himate.db.SessionMetaStore;
import top.dddpeter.himate.memory.SessionMessageStore;

import java.util.List;
import java.util.Map;

/**
 * 会话标题生成（LLM）：首轮对话结束后，用默认档案为会话起一个语义化标题。
 *
 * <p>标题要求语义清晰、可读性好，概括对话核心主题；不限定死字数，仅做 40 字兜底钳制。
 * 默认档案缺失或调用失败时，降级为首条用户消息按句子边界截断的兜底标题。
 */
@Service
public class SessionTitleService {

    private static final Logger log = LoggerFactory.getLogger(SessionTitleService.class);
    /** 标题安全网钳制长度（LLM 正常输出远短于此）。 */
    private static final int MAX_TITLE_LEN = 40;
    /** 送入提示词的首条用户消息长度钳制。 */
    private static final int PROMPT_USER_CHARS = 1500;
    /** 送入提示词的首条回复长度钳制。 */
    private static final int PROMPT_ASSISTANT_CHARS = 1000;

    private final SessionMessageStore messageStore;
    private final SessionMetaStore metaStore;
    private final AiConfig aiConfig;
    private final ModelFactory modelFactory;

    public SessionTitleService(SessionMessageStore messageStore,
                               SessionMetaStore metaStore,
                               AiConfig aiConfig,
                               ModelFactory modelFactory) {
        this.messageStore = messageStore;
        this.metaStore = metaStore;
        this.aiConfig = aiConfig;
        this.modelFactory = modelFactory;
    }

    /**
     * 为会话生成标题并落库，返回最终标题。
     * 生成条件不满足（无消息/无默认档案）或调用失败时返回兜底标题，永不抛异常。
     */
    public String generate(String sessionId) {
        String userText = "";
        String assistantText = "";
        try {
            List<Object> messages = messageStore.load(sessionId);
            for (Object m : messages) {
                if (!(m instanceof Map<?, ?> msg)) {
                    continue;
                }
                String role = String.valueOf(msg.get("role"));
                String content = msg.get("content") == null ? "" : String.valueOf(msg.get("content"));
                if (userText.isEmpty() && "user".equals(role) && !content.isBlank()) {
                    userText = content;
                } else if (!assistantText.isEmpty()) {
                    break; // 首轮两条都已取得
                } else if ("assistant".equals(role) && !content.isBlank()) {
                    assistantText = content;
                }
            }
        } catch (Exception e) {
            log.warn("读取会话消息失败，标题走兜底: sessionId={} {}", sessionId, e.getMessage());
        }
        String fallback = fallbackTitle(userText);
        if (userText.isBlank()) {
            return persist(sessionId, fallback);
        }
        top.dddpeter.himate.model.ModelProfile profile = aiConfig.defaultProfile();
        if (profile == null) {
            return persist(sessionId, fallback);
        }
        try {
            // 标题是十余字短句，不需要思考链：显式关掉 reasoning（同推荐词/教训蒸馏做法）
            String out = modelFactory.chatModelOf(profile, "none").chat(prompt(userText, assistantText));
            String title = sanitize(out);
            if (title.isBlank()) {
                return persist(sessionId, fallback);
            }
            log.info("会话标题已生成: sessionId={} title={}", sessionId, title);
            return persist(sessionId, title);
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("会话标题生成失败，走兜底: sessionId={} {}", sessionId, msg);
            return persist(sessionId, fallback);
        }
    }

    /** 标题落库（语义来源）；会话行不存在时（极端时序）补插一行。 */
    private String persist(String sessionId, String title) {
        try {
            if (!metaStore.updateTitle(sessionId, title)) {
                metaStore.upsertSession(sessionId, title, System.currentTimeMillis(), System.currentTimeMillis(),
                        SessionMetaStore.TITLE_SOURCE_SEMANTIC);
            }
        } catch (Exception e) {
            log.warn("会话标题写库失败: sessionId={} {}", sessionId, e.getMessage());
        }
        return title;
    }

    /** 构造标题生成提示词：语义清晰可读、概括核心主题，不限定死字数，只约束输出形态。 */
    private static String prompt(String userText, String assistantText) {
        return "为下面这段对话生成一个会话标题：语义清晰、可读性好，能概括对话的核心主题或用户意图，"
                + "让人在会话列表里一眼认出这段对话。长度以表达清楚为准，不必刻意压短，也不超过 40 个字。\n"
                + "直接输出标题本身：不要引号、不要句末句号、不要“标题：”之类前缀、不要任何解释。\n\n"
                + "用户：" + clip(userText, PROMPT_USER_CHARS) + "\n"
                + "助手：" + clip(assistantText, PROMPT_ASSISTANT_CHARS);
    }

    /** 兜底标题：优先在句子边界收尾（窗口 36 字），无边界且超窗时以省略号收尾。 */
    static String fallbackTitle(String userText) {
        if (userText == null) {
            return "";
        }
        String s = userText.replaceAll("\\s+", " ").trim();
        if (s.isEmpty()) {
            return "";
        }
        String window = s.length() <= 36 ? s : s.substring(0, 36);
        int cut = -1;
        for (char ch : new char[]{'。', '！', '？', '；', '，', ',', ';'}) {
            int i = window.lastIndexOf(ch);
            if (i > cut) {
                cut = i;
            }
        }
        if (cut >= 12) {
            return window.substring(0, cut + 1);
        }
        // 无可用边界：短文本原样返回，超窗截断并以省略号收尾
        return s.length() <= 36 ? s : window + "…";
    }

    /** 清洗 LLM 输出：剥内联思考块、只取首行、去 markdown 前缀与首尾引号/句末标点，40 字兜底钳制。 */
    static String sanitize(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        // 推理型模型会把思考块内联在正文前：先剥所有闭合块（容忍标签内空白），再兜残留的开/闭标签
        s = s.replaceAll("(?s)<think\\s*>.*?</think\\s*>", "").trim();
        int open = s.indexOf("<think");
        if (open >= 0) {
            // 未闭合的思考块：开标签之后整段都是思考，取其前缀（通常为空）
            s = s.substring(0, open).trim();
        }
        s = s.replaceAll("</think\\s*>", "").trim();
        int nl = s.indexOf('\n');
        if (nl > 0) {
            s = s.substring(0, nl);
        }
        s = s.replaceAll("^[#\\-*>\\s]+", "");
        s = s.replaceAll("^[\"'“”‘’《》\\[(（]+", "").replaceAll("[\"'“”‘’》\\])）。！？!?.]+$", "");
        s = s.trim();
        return s.length() > MAX_TITLE_LEN ? s.substring(0, MAX_TITLE_LEN) : s;
    }

    private static String clip(String s, int max) {
        return s == null ? "" : s.length() <= max ? s : s.substring(0, max);
    }
}
