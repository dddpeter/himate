package top.dddpeter.himate.llm;

import dev.langchain4j.http.client.sse.ServerSentEventParsingHandle;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 在途 LLM 流的会话归属登记与物理取消——真停止的执行层（与其并行的两道防线：停止信号
 * 工具边界自杀、废弃看门狗强制收口）。
 *
 * <p>背景：langchain4j 1.18 在模型层把取消能力全部丢弃（{@code StreamingRequestExecutor}
 * 构造的 {@code ResponseHandle} 从不外传、传给响应处理器的 {@code StreamingHandle} 是
 * {@code CancellationUnsupported} 空实现），但 HTTP 层留着官方取消通道：
 * {@code DefaultServerSentEventParser} 每读一行都检查 {@link ServerSentEventParsingHandle#isCancelled()}，
 * 并把句柄经 {@code ServerSentEventContext} 随每个事件交给监听器；{@code cancel()} 即
 * 置位 + 关闭响应流（连接断开，服务端生成随之停止）。本表在 HttpClient 装饰层
 * （{@link StopCapableHttpClient}）把句柄按会话登记，让 {@code cancelStream} 把正在
 * 生成的思考/正文<b>当刻掐断</b>，而不是等尾流跑完。
 *
 * <p>会话归属：chatRequestTransformer 每轮出站前 {@link #armCurrent} 置位线程绑定
 * （transformer 与该轮 chat 同线程顺序执行——含 agent 循环第 2+ 轮跑在 HTTP 回调线程上的
 * 场景，仓库既有结论），HttpClient 入口 {@link #consumeArmed} 即用即清，并在
 * {@code execute} 期即完成登记——叫停不必等首个事件（连接建立后的思考窗口就够得着）。
 * 未归属的调用（自愈重试、媒体链路、无会话上下文的 Cron 执行器）不登记，退回既有余热语义。
 */
@Slf4j
@Component
public class LlmStreamCancellation {

    /** 本线程即将发起的 LLM 调用归属会话（transformer 置位，HttpClient 入口消费）。 */
    private final ThreadLocal<String> armedSession = new ThreadLocal<>();

    /** 会话 → 在途流登记表（会话锁保证单会话同时至多一个回合，条目通常 0/1 个）。 */
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<InFlight>> inFlight =
            new ConcurrentHashMap<>();

    /**
     * 出站请求构建时登记本轮归属（chatRequestTransformer 每轮调用；memoryId=sessionId）。
     * null/空白视作解除归属（无会话上下文的调用，如 Cron 执行器）。
     */
    public void armCurrent(Object memoryId) {
        String sid = memoryId == null ? null : memoryId.toString();
        if (sid == null || sid.isBlank()) {
            armedSession.remove();
            return;
        }
        armedSession.set(sid);
    }

    /** HttpClient 入口消费归属（即用即清，防池化线程上的陈旧值串到后续无关调用）；未武装返回 null。 */
    public String consumeArmed() {
        String sid = armedSession.get();
        if (sid != null) {
            armedSession.remove();
        }
        return sid;
    }

    /** 登记一条在途流（监听器首个事件到达时调用；同一 InFlight 幂等）。 */
    void register(String sessionId, InFlight flight) {
        CopyOnWriteArrayList<InFlight> flights =
                inFlight.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>());
        flights.addIfAbsent(flight);
    }

    /**
     * 物理掐断某会话的全部在途 LLM 流：置位取消标记（监听器终态据此翻译为
     * {@link top.dddpeter.himate.service.UserStoppedException}），对已捕获的句柄调
     * {@code cancel()}（关响应流断连）。登记表同步摘除——迟到终态的 deregister 幂等空转。
     *
     * @return 实际执行 cancel 的句柄数（0 = 无在途流，或句柄尚未捕获——后者靠首事件补刀）
     */
    public int cancel(String sessionId) {
        if (sessionId == null) {
            return 0;
        }
        List<InFlight> flights = inFlight.remove(sessionId);
        if (flights == null || flights.isEmpty()) {
            return 0;
        }
        int killed = 0;
        for (InFlight flight : flights) {
            flight.markCancelled();
            if (flight.cancelHandle()) {
                killed++;
            }
        }
        log.info("在途 LLM 流物理掐断: sessionId={} 在途={} 已断={}", sessionId, flights.size(), killed);
        return killed;
    }

    /** 流收口摘除登记（监听器终态回调；幂等，cancel 已摘除时空转）。 */
    void deregister(String sessionId, InFlight flight) {
        List<InFlight> flights = inFlight.get(sessionId);
        if (flights != null) {
            flights.remove(flight);
            if (flights.isEmpty()) {
                inFlight.remove(sessionId, flights);
            }
        }
    }

    /** 某会话当前在途流条数（测试/监控）。 */
    public int inFlightCount(String sessionId) {
        List<InFlight> flights = inFlight.get(sessionId);
        return flights == null ? 0 : flights.size();
    }

    /**
     * 一条在途流：HttpClient 装饰层监听器与登记表之间的共享锚点。execute 期即登记进
     * 会话名下，首个事件到达时捕获解析句柄。
     *
     * <p>叫停落在「连接已建立、首个事件未到」的窗口时（句柄还未捕获），取消标记先行置位，
     * 监听器收到首事件时补刀 {@link #cancelHandle()}——停止不必等模型吐出第一个 token。
     */
    public static final class InFlight {

        private volatile ServerSentEventParsingHandle handle;
        private volatile boolean cancelledByUser;

        /** 首个事件捕获解析句柄（同一流的句柄实例恒定，仅首帧绑定）。 */
        void bind(ServerSentEventParsingHandle handle) {
            this.handle = handle;
        }

        void markCancelled() {
            cancelledByUser = true;
        }

        boolean isCancelledByUser() {
            return cancelledByUser;
        }

        /** 执行句柄取消（未捕获返回 false；取消异常吞掉——读循环会随流关闭兜底收口）。 */
        boolean cancelHandle() {
            ServerSentEventParsingHandle h = handle;
            if (h == null) {
                return false;
            }
            try {
                h.cancel();
                return true;
            } catch (Exception e) {
                log.warn("LLM 流句柄取消异常（连接由读循环兜底关闭）: {}", e.getMessage());
                return false;
            }
        }
    }
}
