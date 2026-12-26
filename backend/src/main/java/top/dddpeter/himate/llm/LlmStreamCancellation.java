package top.dddpeter.himate.llm;

import dev.langchain4j.http.client.sse.ServerSentEventParsingHandle;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.config.AgentTuningSettings;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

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
     * 读空闲看门狗调度器（PLAN-LLM-STREAM-IDLE-WATCHDOG）：单线程守护，检查是纯内存比较无 IO。
     * 持有者是本 Spring 单例——装饰器 {@link StopCapableHttpClient} 随 assistant 缓存反复重建，
     * 不该各自持线程池。
     */
    private final ScheduledExecutorService idleWatchdog = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "llm-idle-watchdog");
        t.setDaemon(true);
        return t;
    });

    /** 读空闲阈值（毫秒）；≤0 关闭看门狗。volatile：运行时配置可变。 */
    private volatile long streamIdleTimeoutMs = DEFAULT_STREAM_IDLE_TIMEOUT_MS;

    /** 缺省读空闲阈值：思考模型长思考可能数十秒无输出，正常 token 间隔在毫秒级。 */
    public static final long DEFAULT_STREAM_IDLE_TIMEOUT_MS = 90_000L;
    /** 看门狗检查周期：阈值的 1/4，保证触发时刻误差不超过阈值/4。 */
    private static final long IDLE_CHECK_INTERVAL_DIVISOR = 4L;

    /** 测试/非 Spring 场景：默认阈值。 */
    public LlmStreamCancellation() {
        this(DEFAULT_STREAM_IDLE_TIMEOUT_MS);
    }

    /** Spring 注入：阈值取运行时配置（db 键 agent.llm.stream-idle-timeout-ms）。 */
    @org.springframework.beans.factory.annotation.Autowired
    public LlmStreamCancellation(AgentTuningSettings tuningSettings) {
        this(tuningSettings.llmStreamIdleTimeoutMsOrDefault());
    }

    private LlmStreamCancellation(long idleTimeoutMs) {
        this.streamIdleTimeoutMs = idleTimeoutMs;
    }

    public void setStreamIdleTimeoutMs(long ms) {
        this.streamIdleTimeoutMs = ms;
    }

    public long streamIdleTimeoutMs() {
        return streamIdleTimeoutMs;
    }

    /**
     * 为在途流登记读空闲看门狗：固定周期检查，超阈值无事件即置挂死标记并掐断。
     * 阈值 ≤0 或登记失败（调度器已关闭）静默跳过——看门狗是加速兜底，不是正确性依赖。
     */
    void scheduleIdleWatch(String sessionId, InFlight flight) {
        long timeout = streamIdleTimeoutMs;
        if (timeout <= 0) {
            return;
        }
        try {
            long interval = Math.max(50L, timeout / IDLE_CHECK_INTERVAL_DIVISOR);
            ScheduledFuture<?> future = idleWatchdog.scheduleWithFixedDelay(() -> {
                if (flight.settled) {
                    return;
                }
                if (!flight.isIdleTimedOut()) {
                    if (!flight.isIdle(timeout)) {
                        return;
                    }
                    log.warn("LLM 流读空闲超时（{}ms 无事件），判定上游挂死并掐断: sessionId={}", timeout, sessionId);
                    flight.markIdleTimedOut();
                    flight.cancelHandle();
                    return;
                }
                // 已掐断一个周期仍无终态（cancel 没能关掉流 / 句柄未捕获）：看门狗自己驱动收口，
                // 否则只能等 5 分钟租约收割。settled CAS 在监听器侧保证终态只到一次。
                Runnable driver = flight.terminalDriver;
                if (driver != null) {
                    log.warn("LLM 流掐断后解析器未收口，看门狗驱动终态: sessionId={}", sessionId);
                    driver.run();
                }
            }, timeout, interval, TimeUnit.MILLISECONDS);
            flight.idleWatch = future;
        } catch (Exception e) {
            log.warn("读空闲看门狗登记失败（跳过）: sessionId={} error={}", sessionId, e.getMessage());
        }
    }

    /** 流收口取消看门狗任务（幂等）。 */
    void cancelIdleWatch(InFlight flight) {
        ScheduledFuture<?> f = flight.idleWatch;
        if (f != null) {
            f.cancel(false);
        }
    }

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

    /**
     * 只读当前线程的归属（不消费）：自愈层在 chat 入口记下本次调用属于哪个会话，瞬态重试时据此
     * 往该会话推过程事件。chat 入口与 transformer 的 {@link #armCurrent} 同线程顺序执行。
     */
    public String peekArmed() {
        return armedSession.get();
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
        /** 读空闲看门狗置位：上游静默挂死（与用户停止严格区分，终态翻译不同）。 */
        private volatile boolean idleTimedOut;
        /** 最近事件时刻（续租锚点）；登记即视为有活动，首事件前的窗口不计空闲。 */
        private volatile long lastEventAt = System.currentTimeMillis();
        /** 看门狗任务引用（收口取消用；由调度器单线程与收尾线程访问，volatile 足够）。 */
        private volatile ScheduledFuture<?> idleWatch;
        /** 流是否已收口（看门狗检查短路用，避免收口后误报）。 */
        volatile boolean settled;
        /** 终态驱动回调（看门狗 cancel 后解析器仍不收口时的兜底；settled CAS 保证只到一次）。 */
        volatile Runnable terminalDriver;

        /** 首个事件捕获解析句柄（同一流的句柄实例恒定，仅首帧绑定）。 */
        void bind(ServerSentEventParsingHandle handle) {
            this.handle = handle;
        }

        /** 收到事件续租（每个 SSE 事件调用一次）。 */
        void touch() {
            lastEventAt = System.currentTimeMillis();
        }

        /** 是否读空闲超阈值（无事件时长 > idleMs）。 */
        boolean isIdle(long idleMs) {
            return System.currentTimeMillis() - lastEventAt > idleMs;
        }

        void markCancelled() {
            cancelledByUser = true;
        }

        boolean isCancelledByUser() {
            return cancelledByUser;
        }

        void markIdleTimedOut() {
            idleTimedOut = true;
        }

        boolean isIdleTimedOut() {
            return idleTimedOut;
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
