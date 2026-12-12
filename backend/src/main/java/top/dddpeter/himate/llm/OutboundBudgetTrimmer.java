package top.dddpeter.himate.llm;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.dddpeter.himate.memory.ChatMessageText;

import java.util.ArrayList;
import java.util.List;

/**
 * 出站预算裁剪防线（吸收 picoclaw trimHistoryToFitContextWindow / agentscope
 * HarnessContextBuilder 的做法）：请求发往上游前按档案窗口估算 token，超窗则按「回合」
 * 裁掉最旧的历史——最后一回合（当前问答链）永不裁，system 前缀恒保留。
 *
 * <p>定位是<b>最后防线</b>而非日常裁剪：记忆层
 * {@link top.dddpeter.himate.memory.AutoCompactingChatMemory} 在
 * 0.6×窗口处就会折叠/降级，本类只在压缩失败退避、估算失配等压缩滞后场景兜底——
 * 真实撞上 provider 400 之前把最旧回合截掉，避免整轮对话直接报错。
 *
 * <p><b>只裁出站请求、不动记忆</b>（picoclaw 同款 per-request 装配）：裁剪是确定性的，
 * 下次请求按同一规则重裁，结果稳定；记忆层的持久治理仍由 markContextOverflow 强制折叠
 * 闭环负责，两层各管各的，避免装饰器层反向改记忆的并发耦合。
 *
 * <p>裁剪边界规则：起点必须落在 {@link UserMessage}（回合起点）——工具调用序列
 * （AiMessage+toolRequests → ToolExecutionResultMessage）只在回合内部出现，从回合起点
 * 裁保证配对永不切开；即使整条边界回退也只多保留不产生孤儿 tool result。
 */
public final class OutboundBudgetTrimmer {

    private static final Logger log = LoggerFactory.getLogger(OutboundBudgetTrimmer.class);

    /** 预算系数：估算超 窗口×该值 才裁（余量留给输出 token、工具 schema 与估算误差）。 */
    static final double BUDGET_RATIO = 0.9;
    /** 每条消息固定开销（对齐 AutoCompactingChatMemory.PER_MESSAGE_OVERHEAD 口径）。 */
    private static final int PER_MESSAGE_OVERHEAD = 8;

    private OutboundBudgetTrimmer() {
    }

    /**
     * 出站裁剪入口：contextWindow ≤ 0 或序列不含 UserMessage 时原样返回。
     *
     * @param contextWindow 档案上下文窗口（token）；0/负数 = 不裁（窗口未知的档案由记忆层兜底）
     */
    public static ChatRequest apply(ChatRequest request, long contextWindow) {
        if (request == null || contextWindow <= 0) {
            return request;
        }
        List<ChatMessage> messages = request.messages();
        if (messages == null || messages.isEmpty()) {
            return request;
        }
        List<ChatMessage> trimmed = trimToFit(messages, contextWindow);
        if (trimmed == messages) {
            return request;
        }
        log.warn("出站预算裁剪: est>{}tok, {} 条 → {} 条（裁最旧回合，记忆不动，压缩滞后兜底）",
                budgetOf(contextWindow), messages.size(), trimmed.size());
        return request.toBuilder().messages(trimmed).build();
    }

    /** 预算 = 窗口 × 系数（供日志与单测对齐）。 */
    static long budgetOf(long contextWindow) {
        return (long) (contextWindow * BUDGET_RATIO);
    }

    /**
     * 按预算裁最旧回合。返回原 list 引用表示无需裁剪（预算内 / 无裁剪落点）。
     */
    static List<ChatMessage> trimToFit(List<ChatMessage> messages, long contextWindow) {
        long budget = budgetOf(contextWindow);
        // system 前缀恒保留
        int systemEnd = 0;
        while (systemEnd < messages.size() && messages.get(systemEnd) instanceof SystemMessage) {
            systemEnd++;
        }
        int[] toks = new int[messages.size()];
        long total = 0;
        for (int i = 0; i < messages.size(); i++) {
            toks[i] = PER_MESSAGE_OVERHEAD + ChatMessageText.tokenEstimate(messages.get(i));
            total += toks[i];
        }
        if (total <= budget) {
            return messages;
        }
        // 从尾部往前累计（最后一回合永在预算内优先）；放不下即止，keepFrom=首个放不下的下标
        long acc = 0;
        for (int i = 0; i < systemEnd; i++) {
            acc += toks[i];
        }
        long sysToks = acc;
        int overBudgetIdx = messages.size();
        for (int i = messages.size() - 1; i >= systemEnd; i--) {
            if (acc + toks[i] > budget) {
                overBudgetIdx = i;
                break;
            }
            acc += toks[i];
        }
        // 回合边界钳制：落点必须落在 UserMessage（回合起点，保证工具配对不被切开），
        // 且从落点到末尾必须真的回到预算内——落点回合独大时连整个回合一起丢，
        // 继续找下一个回合起点。钳到末尾都没有有效落点的罕见形态原样放行
        // （宁可 provider 400 走 overflow 恢复闭环，也不裁出孤儿 tool result）。
        int keepFrom = overBudgetIdx;
        while (keepFrom < messages.size()) {
            if (!(messages.get(keepFrom) instanceof UserMessage) || keepFrom <= systemEnd) {
                keepFrom++;
                continue;
            }
            long kept = 0;
            for (int i = keepFrom; i < messages.size(); i++) {
                kept += toks[i];
            }
            if (sysToks + kept <= budget) {
                break;
            }
            keepFrom++;
        }
        if (keepFrom >= messages.size()) {
            return messages;
        }
        List<ChatMessage> out = new ArrayList<>(messages.subList(0, systemEnd));
        out.addAll(messages.subList(keepFrom, messages.size()));
        return out;
    }
}
