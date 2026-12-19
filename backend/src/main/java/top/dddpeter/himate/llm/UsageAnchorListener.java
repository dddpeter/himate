package top.dddpeter.himate.llm;

import dev.langchain4j.model.chat.listener.ChatModelErrorContext;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.output.TokenUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 同步链路真实用量锚点监听器：每次 HTTP 调用完成后把模型返回的 input+output token
 * 经路由器注入会话记忆（压缩/降级触发只吃这个锚点，本地一概不估算）。
 *
 * <p>会话路由靠 {@code AssistantRegistry.CURRENT_SESSION_ID} ThreadLocal（同步 chat 入口
 * 全程持有）：流式回调跑在 HTTP 客户端线程上不可见（路由为空直接跳过，流式链路由
 * HiMateService 的 onIntermediateResponse 注入 per-round 小计）；摘要模型/意图分类器等
 * 同步辅助调用在会话线程上会短暂改写锚点，但下一跳对话调用的真实用量随即覆盖，自校正。
 *
 * <p>所有回调内部兜异常：监听器自身故障绝不能打断聊天链路，最多丢一次锚点更新。
 */
public class UsageAnchorListener implements ChatModelListener {

    /** 拆分口径路由（压力锚 input+output / 展示锚 input-only）。 */
    @FunctionalInterface
    public interface AnchorRouter {
        void accept(String sessionId, long pressureTokens, long displayTokens);
    }

    private static final Logger log = LoggerFactory.getLogger(UsageAnchorListener.class);

    /** 路由器：sessionId → (压力锚, 展示锚) 注入（AssistantRegistry::updateRealUsage）。可空（无路由即丢弃）。 */
    private final AnchorRouter router;

    public UsageAnchorListener(AnchorRouter router) {
        this.router = router;
    }

    @Override
    public void onRequest(ChatModelRequestContext context) {
        // 锚点只在响应期注入
    }

    @Override
    public void onResponse(ChatModelResponseContext context) {
        try {
            AnchorRouter r = router;
            if (r == null) {
                return;
            }
            String sessionId = top.dddpeter.himate.service.AssistantRegistry.CURRENT_SESSION_ID.get();
            if (sessionId == null || sessionId.isBlank()) {
                return;   // 非会话线程（流式回调/摘要独立线程）：锚点由各自链路负责
            }
            TokenUsage usage = context.chatResponse().metadata() != null
                    ? context.chatResponse().metadata().tokenUsage()
                    : null;
            if (usage == null || usage.inputTokenCount() == null || usage.outputTokenCount() == null) {
                return;   // 上游未回传用量：无锚不动旧值
            }
            r.accept(sessionId, usage.inputTokenCount().longValue() + usage.outputTokenCount().longValue(),
                    usage.inputTokenCount().longValue());
        } catch (Exception e) {
            log.debug("真实用量锚点注入失败（忽略）: {}", e.toString());
        }
    }

    @Override
    public void onError(ChatModelErrorContext context) {
        // 调用失败无用量可锚
    }
}
