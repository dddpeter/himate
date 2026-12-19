package top.dddpeter.himate.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;

/**
 * Agent 轮次追踪注册表（会话级）：统计一次回复内 LLM 的调用次数（每轮"思考→工具"算一轮，
 * 最终作答是最后一轮），并逐轮向流推送 {@code round} 事件供前端实时展示"第 N 轮"。
 *
 * <p>计数点在 {@code chatRequestTransformer}——langchain4j 对 agent 循环的**每一轮**都重新应用
 * transformer（含最终作答轮），且 BiFunction 形式的 transformer 第二参数就是 memoryId（= sessionId），
 * 线程无关：langchain4j 流式多轮的第 2+ 轮请求构建/工具执行跑在 HTTP 客户端回调线程上，
 * ThreadLocal 会话态在那里不可见，因此本类按 memoryId 键控而不是 ThreadLocal。
 *
 * <p>生命周期：{@code chatStream} 建 hub 后 {@link #register}，流收尾器（finisher，所有权守卫
 * 已覆盖超时/顶替路径）{@link #remove}。同一会话被会话锁串行化，跨会话互不干扰；
 * 未注册会话的 {@link #bump} 静默跳过（同步 chat 路径、demo 链路等未接入处零成本放行）。
 */
@Component
public class AgentRoundTracker {

    private static final Logger log = LoggerFactory.getLogger(AgentRoundTracker.class);

    /** 单个流式请求的轮次状态：计数 + 逐轮发射器 + 本回合各跳 token 累加。 */
    private record Track(AtomicInteger rounds, IntConsumer sink, AtomicLong turnTokens) {}

    private final ConcurrentHashMap<String, Track> tracks = new ConcurrentHashMap<>();

    /** 注册某会话的轮次追踪；sink 收到 1 起始的轮次序号（每轮 LLM 调用前回调一次）。 */
    public void register(String sessionId, IntConsumer sink) {
        tracks.put(sessionId, new Track(new AtomicInteger(0), sink, new AtomicLong(0)));
    }

    /** 移除某会话的追踪（收尾调用；幂等）。 */
    public void remove(String sessionId) {
        tracks.remove(sessionId);
    }

    /** 某会话当前轮数（未注册/已移除返回 0）。 */
    public int current(String sessionId) {
        Track track = tracks.get(sessionId);
        return track == null ? 0 : track.rounds().get();
    }

    /**
     * 累加本回合一跳的真实用量（input+output，模型返回值）：回合内多轮工具循环的累计成本，
     * 与「当前上下文水位」（最后一跳 input）是两个口径——前者是成本视角，后者是占用视角。
     * 未注册的 memoryId 静默跳过。
     */
    public void addTokens(Object memoryId, long tokens) {
        if (memoryId == null || tokens <= 0) {
            return;
        }
        Track track = tracks.get(memoryId.toString());
        if (track != null) {
            track.turnTokens().addAndGet(tokens);
        }
    }

    /** 本回合累计 token（未注册/已移除返回 0）。 */
    public long turnTokens(String sessionId) {
        Track track = tracks.get(sessionId);
        return track == null ? 0 : track.turnTokens().get();
    }

    /**
     * 轮次自增并发射（chatRequestTransformer 每轮调用）：返回新轮次序号。
     * 未注册的 memoryId 静默跳过返回 0——同步路径/未接入链路零成本放行。
     * 发射失败只记 debug，不影响请求构建（流可能已被客户端断开）。
     */
    public int bump(Object memoryId) {
        if (memoryId == null) {
            return 0;
        }
        Track track = tracks.get(memoryId.toString());
        if (track == null) {
            return 0;
        }
        int round = track.rounds().incrementAndGet();
        try {
            track.sink().accept(round);
        } catch (Exception e) {
            log.debug("round 事件发射失败（忽略）: sessionId={} round={} error={}", memoryId, round, e.getMessage());
        }
        return round;
    }
}
