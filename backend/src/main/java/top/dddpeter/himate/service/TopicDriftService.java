package top.dddpeter.himate.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import top.dddpeter.himate.config.AiConfig;
import top.dddpeter.himate.config.ModelFactory;
import top.dddpeter.himate.db.SessionTopicStore;
import top.dddpeter.himate.memory.SessionMessageStore;
import top.dddpeter.himate.model.ModelProfile;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 会话主题轨迹（PLAN-TOPIC-TIMELINE）：每轮收尾判定「这轮是否换题」，漂移才落新节点。
 *
 * <p>为什么不在每轮都记一个节点：对话里多数轮次仍在同一主题上，逐轮落点会让时间轴
 * 退化成一堆重复节点，且每次都要多打一次 LLM。这里只在判定为换题时追加，同主题只延长区间。
 *
 * <p>成本与失败口径：每轮一次极短提示词调用（关思考），异步执行、结果只落库不回灌对话；
 * 任何失败（无默认档案、调用报错、解析不出）一律静默跳过——本轮不记录，不影响回复，
 * 下一轮照常判定。宁可少一个节点，也不能让可视化功能拖慢或搞坏主线对话。
 */
@Service
public class TopicDriftService {

    private static final Logger log = LoggerFactory.getLogger(TopicDriftService.class);

    /** 送入提示词的最近轮次文本长度钳制（判定主题只要大意，不需要全文）。 */
    private static final int PROMPT_TURN_CHARS = 600;
    /** 提示词里回看的历史轮数：够判断「是否延续上文」即可。 */
    private static final int CONTEXT_TURNS = 3;

    private final SessionMessageStore messageStore;
    private final SessionTopicStore topicStore;
    private final AiConfig aiConfig;
    private final ModelFactory modelFactory;

    /** 单线程串行：同一会话的判定必须按轮次顺序落库，否则区间会错乱。 */
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "topic-drift");
        t.setDaemon(true);
        return t;
    });

    /** 会话内回合计数（进程内；重启归零后按已有轨迹末行的 end_turn 续号）。 */
    private final Map<String, AtomicInteger> turnCounters = new java.util.concurrent.ConcurrentHashMap<>();

    public TopicDriftService(SessionMessageStore messageStore, SessionTopicStore topicStore,
                             AiConfig aiConfig, ModelFactory modelFactory) {
        this.messageStore = messageStore;
        this.topicStore = topicStore;
        this.aiConfig = aiConfig;
        this.modelFactory = modelFactory;
    }

    /**
     * 异步记录一轮的主题（回合收尾调用，立即返回）。
     *
     * @param sessionId    会话 id
     * @param userMessage  本轮用户消息（判定素材）
     * @param assistantText 本轮助手回复（判定素材，可为空）
     */
    public void recordAsync(String sessionId, String userMessage, String assistantText) {
        if (sessionId == null || sessionId.isBlank() || userMessage == null || userMessage.isBlank()) {
            return;
        }
        try {
            worker.submit(() -> recordQuietly(sessionId, userMessage, assistantText));
        } catch (Exception e) {
            log.debug("主题判定入队失败（忽略）: {}", e.getMessage());
        }
    }

    /** 同步执行一次判定（单测直调；生产走 {@link #recordAsync}）。永不抛异常。 */
    void recordQuietly(String sessionId, String userMessage, String assistantText) {
        try {
            ModelProfile profile = aiConfig.defaultProfile();
            if (profile == null) {
                return; // 无默认档案：不记录，不报错
            }
            int turnNo = nextTurnNo(sessionId);
            String current = topicStore.currentLabel(sessionId);
            String label = current == null
                    ? sanitizeLabel(modelFactory.chatModelOf(profile, "none")
                            .chat(firstTopicPrompt(userMessage, assistantText)))
                    : decideDrift(profile, current, sessionId, userMessage, assistantText);
            if (label == null || label.isBlank()) {
                return; // 判定失败/无结论：本轮不记录
            }
            boolean newSegment = topicStore.appendOrExtend(sessionId, label, turnNo, System.currentTimeMillis());
            if (newSegment) {
                log.info("对话主题转移: sessionId={} turn={} {} → {}", sessionId, turnNo, current, label);
            }
        } catch (Exception e) {
            // 可视化是旁路能力：任何异常都不外泄
            log.debug("主题判定失败（忽略）: sessionId={} {}", sessionId, e.getMessage());
        }
    }

    /** 会话删除时清掉主题轨迹与回合计数（级联清理；失败静默）。 */
    public void forgetSession(String sessionId) {
        turnCounters.remove(sessionId);
        topicStore.delete(sessionId);
    }

    /**
     * 已主题延续/漂移判定：返回本轮应落的主题名。
     * 模型回答「延续」→ 返回既有主题名（延长区间）；回答「漂移」→ 返回新主题名（起新行）。
     */
    private String decideDrift(ModelProfile profile, String current, String sessionId,
                               String userMessage, String assistantText) {
        String out = modelFactory.chatModelOf(profile, "none")
                .chat(driftPrompt(current, recentContext(sessionId), userMessage, assistantText));
        String raw = out == null ? "" : out.trim();
        if (raw.startsWith("延续")) {
            return current;
        }
        // 「漂移：xxx」或直接给主题名：取冒号之后（无冒号则整体）
        int colon = Math.max(raw.indexOf('：'), raw.indexOf(':'));
        String label = colon >= 0 ? raw.substring(colon + 1) : raw;
        return sanitizeLabel(label);
    }

    /** 会话首轮：直接起一个主题名。 */
    private static String firstTopicPrompt(String userMessage, String assistantText) {
        return "用不超过 12 个字概括下面这段对话的主题，作为主题标签。\n"
                + "直接输出标签本身：不要引号、不要句号、不要「主题：」之类前缀、不要任何解释。\n\n"
                + "用户：" + clip(userMessage, PROMPT_TURN_CHARS) + "\n"
                + "助手：" + clip(assistantText, PROMPT_TURN_CHARS);
    }

    /** 后续轮次：判断是否还在原主题上，漂移则给出新标签。 */
    private static String driftPrompt(String current, String context, String userMessage, String assistantText) {
        return "判断下面这轮对话是否仍在原主题上。\n"
                + "原主题：" + current + "\n"
                + (context.isBlank() ? "" : "此前的对话：\n" + context + "\n")
                + "本轮用户：" + clip(userMessage, PROMPT_TURN_CHARS) + "\n"
                + "本轮助手：" + clip(assistantText, PROMPT_TURN_CHARS) + "\n\n"
                + "若仍属于原主题，只输出两个字：延续\n"
                + "若转向了新话题，输出「漂移：」加上不超过 12 个字的新主题标签。\n"
                + "只输出这一行结果，不要任何解释。";
    }

    /** 最近几轮用户消息作为上文（读不到就空串——判定退化为「只看本轮」）。 */
    private String recentContext(String sessionId) {
        try {
            List<Object> messages = messageStore.load(sessionId);
            List<String> users = new java.util.ArrayList<>();
            for (Object m : messages) {
                if (!(m instanceof Map<?, ?> msg)) {
                    continue;
                }
                if ("user".equals(String.valueOf(msg.get("role")))) {
                    Object content = msg.get("content");
                    if (content != null && !String.valueOf(content).isBlank()) {
                        users.add(String.valueOf(content));
                    }
                }
            }
            int from = Math.max(0, users.size() - 1 - CONTEXT_TURNS);
            List<String> tail = users.subList(from, Math.max(from, users.size() - 1));
            StringBuilder sb = new StringBuilder();
            for (String u : tail) {
                sb.append("- ").append(clip(u, 200)).append('\n');
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 回合号：进程内计数；重启后按已有轨迹的末回合续号（避免重复 1）。 */
    private int nextTurnNo(String sessionId) {
        AtomicInteger counter = turnCounters.computeIfAbsent(sessionId, k -> {
            int base = 0;
            List<Map<String, Object>> rows = topicStore.list(k);
            if (!rows.isEmpty()) {
                Object endTurn = rows.get(rows.size() - 1).get("endTurn");
                if (endTurn instanceof Number n) {
                    base = n.intValue();
                }
            }
            return new AtomicInteger(base);
        });
        return counter.incrementAndGet();
    }

    /** 主题名清洗：剥引号/前缀/标点，句末截断，长度钳制（纯函数，供单测）。 */
    static String sanitizeLabel(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        s = s.replaceAll("(?s)<think\\s*>.*?</think\\s*>", "").trim();
        int open = s.indexOf("<think");
        if (open >= 0) {
            s = s.substring(0, open).trim();
        }
        int nl = s.indexOf('\n');
        if (nl > 0) {
            s = s.substring(0, nl);
        }
        s = s.replaceAll("^(漂移|延续)\\s*[：:]?\\s*", "");
        s = s.replaceAll("^[\"'“”‘’《》\\[(（]+", "").replaceAll("[\"'“”‘’》\\])）。！？!?.,，;；]+$", "");
        s = s.trim();
        return s.length() > SessionTopicStore.MAX_LABEL_LEN
                ? s.substring(0, SessionTopicStore.MAX_LABEL_LEN) : s;
    }

    private static String clip(String s, int max) {
        return s == null ? "" : s.length() <= max ? s : s.substring(0, max);
    }
}
