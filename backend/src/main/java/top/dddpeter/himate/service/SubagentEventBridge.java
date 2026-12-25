package top.dddpeter.himate.service;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.service.tool.ToolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 子代理过程事件桥（PLAN-SUBAGENT-VISUAL）。
 *
 * <p><b>要解决的问题</b>：子代理（scout/worker）在自己的线程里跑，工具调用只落
 * {@code tool_call_stats} 库，前端<b>看不到任何过程</b>——主会话只是一次黑盒等待
 * （实测只读档 14s、可写档 71s、最坏 500s）。用户既不知道它在干什么，也看不到
 * 自动放行机制放行了什么（子代理内的确认卡已改为自动批准，见 WorkerAutoApprove）。
 *
 * <p><b>机制</b>：子代理的工具面挂 {@link ForwardingToolExecutor}（执行前发 tool、
 * 执行后发 result），模型挂 {@link TurnListener}（每轮响应发该轮输出）。事件经
 * {@link StreamHub} 投递到<b>主会话</b>的 SSE 流——工具的 memoryId 就是主会话 id，
 * 路由天然正确，多窗口观看端同步可见。
 *
 * <p><b>为什么独立事件而不是复用 tool_call</b>：子代理动辄十几轮，混进主会话时间线
 * 会淹没主会话自己的推理脉络。独立 {@code subagent} 事件让前端能把它渲染成
 * 独立折叠组（默认收起，展开看 turns/输出）。
 *
 * <p><b>线程纪律</b>：回调只在子代理线程执行，本类只做「拼事件 + 投递」，
 * 不发网络请求（hub.send 内部有各自的容错），投递失败只 warn。
 */
public final class SubagentEventBridge {

    private static final Logger log = LoggerFactory.getLogger(SubagentEventBridge.class);

    /** 子代理档位：只读侦察。 */
    public static final String TIER_SCOUT = "scout";
    /** 子代理档位：可写执行。 */
    public static final String TIER_WORKER = "worker";

    private final StreamHub hub;
    private final String workerId;
    private final String tier;
    /** 子代理内部轮次计数（从 1 起）。 */
    private final AtomicInteger round = new AtomicInteger();
    /**
     * 事件观察者（可测形态）：每条发出的事件载荷都会喂给它。
     *
     * <p>生产恒为 null——{@code SseEventBuilder} 不暴露 data 内容，只靠实发验证会让
     * 单测只能验「没抛异常」。留这个钩子是为了让「桥确实发了这条事件、内容对不对」
     * 可被单测钉住。
     */
    private final java.util.function.Consumer<Map<String, Object>> observer;

    public SubagentEventBridge(StreamHub hub, String workerId, String tier) {
        this(hub, workerId, tier, null);
    }

    public SubagentEventBridge(StreamHub hub, String workerId, String tier,
                               java.util.function.Consumer<Map<String, Object>> observer) {
        this.hub = hub;
        this.workerId = workerId;
        this.tier = tier;
        this.observer = observer;
    }

    public String workerId() {
        return workerId;
    }

    public int currentRound() {
        return round.get();
    }

    /**
     * 子代理终态事件：折叠组据此从「运行中」切到「已完成/超时/失败」。
     *
     * <p>终态单独发一条（而非复用工具事件）：前端折叠组的状态字段是子代理级别的，
     * 与单次工具调用结束不是一回事。
     */
    public void finalEvent(String status) {
        emit(round.get(), "final", Map.of("status", status == null ? "done" : status));
    }

    /** 工具调用转发包装：执行前发 tool 事件、执行后发 result 事件。
     *
     * <p>包在子代理工具面的<b>最外层</b>（幽灵守卫之外）——被幽灵守卫拦下的调用
     * 不算「执行了」，但也应让用户看到「子代理被取消了」；实际拦截事件由
     * WorkerStopGuard 抛错路径承担，这里只如实转发真实执行。
     */
    public ToolExecutor forward(ToolExecutor delegate) {
        return new ForwardingToolExecutor(delegate);
    }

    /** 模型监听器：每轮响应把该轮模型输出转发出去（子代理的「turn」）。 */
    public ChatModelListener turnListener() {
        return new TurnListener();
    }

    /**
     * 转发一次子代理事件（旁路容错：投递失败只 warn，绝不影响子代理执行）。
     *
     * <p>快照键按「子代理 + 事件种类 + 轮次/工具」细分：StreamHub 的过程快照是
     * <b>覆盖式</b>（同键只留最新一条），若按 kind 粗分，turn 事件会互相顶掉——
     * 子代理十几轮只剩最后一轮，展开后什么也看不到。
     */
    private void emit(Integer roundNo, String kind, Map<String, Object> extra) {
        Map<String, Object> payload = top.dddpeter.himate.model.SseEvent.subagentPayload(
                workerId, tier, roundNo, kind, extra);
        if (observer != null) {
            observer.accept(payload);
        }
        if (hub == null) {
            return;
        }
        try {
            String key = "subagent-" + workerId + "-" + kind + "-" + snapshotSuffix(kind, extra);
            hub.sendProcess(key, top.dddpeter.himate.model.SseEvent.subagent(workerId, tier, roundNo, kind, extra));
        } catch (Exception e) {
            log.warn("子代理事件投递失败（忽略）: workerId={} kind={} {}", workerId, kind, e.getMessage());
        }
    }

    /** 快照键后缀：轮次事件按轮次号、工具事件按 toolId、终态事件固定。 */
    private String snapshotSuffix(String kind, Map<String, Object> extra) {
        if ("turn".equals(kind)) {
            return "r" + round.get();
        }
        if ("tool".equals(kind)) {
            Object toolId = extra == null ? null : extra.get("toolId");
            return toolId == null ? "t" + System.nanoTime() : String.valueOf(toolId);
        }
        return "end";
    }

    /** 工具调用转发器。 */
    private final class ForwardingToolExecutor implements ToolExecutor {

        private final ToolExecutor delegate;

        ForwardingToolExecutor(ToolExecutor delegate) {
            this.delegate = delegate;
        }

        @Override
        public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
            String toolId = "sub-" + workerId + "-" + System.nanoTime();
            String name = request == null ? "?" : request.name();
            emit(round.get(), "tool", Map.of(
                    "toolId", toolId,
                    "toolName", name,
                    "input", request == null ? "" : String.valueOf(request.arguments())));
            long start = System.nanoTime();
            try {
                ToolExecutionResult result = delegate.executeWithContext(request, context);
                String text = result == null ? null : result.resultText();
                emit(round.get(), "tool", Map.of(
                        "toolId", toolId,
                        "toolName", name,
                        "output", text == null ? "" : text,
                        "durationMs", (System.nanoTime() - start) / 1_000_000L,
                        "done", true));
                return result;
            } catch (RuntimeException | Error e) {
                emit(round.get(), "tool", Map.of(
                        "toolId", toolId,
                        "toolName", name,
                        "output", "失败：" + e.getMessage(),
                        "durationMs", (System.nanoTime() - start) / 1_000_000L,
                        "done", true));
                throw e;
            }
        }

        @Override
        public String execute(ToolExecutionRequest request, Object memoryId) {
            return delegate.execute(request, memoryId);
        }
    }

    /** 模型轮次监听器：捕获子代理每轮的模型输出。 */
    private final class TurnListener implements ChatModelListener {

        @Override
        public void onRequest(ChatModelRequestContext context) {
            // 无需处理：轮次在响应到达时计数
        }

        @Override
        public void onResponse(ChatModelResponseContext context) {
            try {
                int r = round.incrementAndGet();
                // text() 可能为 null（纯工具调用的轮次没有正文）——String.valueOf(null) 会得到
                // 字符串 "null" 并原样渲染到前端，这里显式归一为空串
                String text = "";
                if (context.chatResponse() != null && context.chatResponse().aiMessage() != null
                        && context.chatResponse().aiMessage().text() != null) {
                    text = context.chatResponse().aiMessage().text();
                }
                emit(r, "turn", Map.of("text", text));
            } catch (Exception e) {
                log.warn("子代理轮次事件转发失败（忽略）: workerId={} {}", workerId, e.getMessage());
            }
        }
    }
}
