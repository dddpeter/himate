package top.dddpeter.himate.config;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 工具重复调用熔断（2026-12-08 飞书死循环事故）：同一会话内<b>工具名+参数完全相同</b>的
 * 调用连续超过 {@link #MAX_IDENTICAL_CALLS} 次即不再执行，改写为带行动指引的结构化错误——
 * 模型拿到的结果一样，再执行也不会变，原地重试只会烧轮数预算。
 *
 * <p>事故样本：`git log --since="2026-12-08 00:00" | wc -l` 在该环境恒返回空，模型连发
 * 52+ 次同参调用，chat 链路轮数预算（默认 200）远未触顶，压缩摘要都写出「勿再循环重试」
 * 后压缩完接着循环。轮数预算是「总量闸」，本守卫是「重放闸」：参数不变的重试在
 * {@link #MAX_IDENTICAL_CALLS} 次内就死，参数有变化（模型换思路）则重新计数不受影响。
 * 2026-12-09 二次实证：拦截文案对弱模型完全免疫（count 涨到 32 循环不灭）——拦截满
 * {@link #ABORT_AFTER_BLOCKED} 次即抛 {@link top.dddpeter.himate.llm.ToolLoopAbortedError}
 * 硬终止回合（Error 穿透 langchain4j 的 catch(Exception)，由 HiMateService 按
 * REPEAT_LOOP_ABORTED 收口）。
 *
 * <p>语义细节：
 * <ul>
 *   <li>「连续」口径：中间穿插任何不同签名（换工具/换参数）即重置计数——允许模型
 *       「换着试」，只拦 byte 级原样重放；签名按参数文本剥空白比对（同内容不同排版算同一签名）。</li>
 *   <li>时间窗 {@link #STREAK_WINDOW_MS}：距上次同参调用超窗即重置——跨回合问同一问题
 *       （间隔分钟级）不误伤；回合内死循环的节奏是秒级，窗内照拦。</li>
 *   <li>拦截计数继续累加：模型无视指引继续重发，继续拦（不再产生真实执行）。</li>
 * </ul>
 *
 * <p>接入点：{@link McpFirstToolProvider#provideTools} 对全部工具（内置 + MCP）统一包一层，
 * MCP 工具包在 {@link McpToolGuard} 外侧（拦截优先于执行，熔断的调用不产生真实网络/子进程开销）。
 * 状态按 chatMemoryId（= sessionId）隔离，per-provider 实例——同步/流式/研究链路各自的
 * provider 各自计数，单回合只会走其中一条链路，互不串扰。
 */
public class ToolRepetitionGuard implements ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolRepetitionGuard.class);

    /** 同参连击放行上限：第 1、2 次放行（容忍瞬时失败重试），第 3 次起拦截。 */
    static final int MAX_IDENTICAL_CALLS = 2;
    /** 引导放弃阈值：拦截后模型仍原样重发达该次数（count 超过 MAX_IDENTICAL_CALLS +
     * ABORT_AFTER_BLOCKED）即抛 {@link ToolLoopAbortedError} 终止回合——2026-12-09 实证
     * 弱模型对拦截文案完全免疫（count 一路涨到 32），纯文本引导灭不了循环。 */
    static final int ABORT_AFTER_BLOCKED = 4;
    /** 连击时间窗：超窗视为新一轮意图（跨回合不误伤），窗内照常累加。 */
    static final long STREAK_WINDOW_MS = 90_000L;

    /** 单会话连击状态：上次签名 + 连续次数 + 最近一次真实执行时刻。 */
    private record Streak(String signature, int count, long lastAt) {
    }

    private final ToolExecutor delegate;
    private final Map<String, Streak> streaks = new ConcurrentHashMap<>();
    /** 测试缝：可注入假时钟构造超窗场景。 */
    private final LongSupplier clock;

    public ToolRepetitionGuard(ToolExecutor delegate) {
        this(delegate, System::currentTimeMillis);
    }

    ToolRepetitionGuard(ToolExecutor delegate, LongSupplier clock) {
        this.delegate = delegate;
        this.clock = clock;
    }

    /** 测试缝：内层委托（包装断言用，包可见）。 */
    ToolExecutor delegate() {
        return delegate;
    }

    @Override
    public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
        Object memoryId = context == null ? null : context.chatMemoryId();
        String blockReason = check(request, memoryId);
        if (blockReason != null) {
            return ToolExecutionResult.builder().isError(true).resultText(blockReason).build();
        }
        return delegate.executeWithContext(request, context);
    }

    @Override
    public String execute(ToolExecutionRequest request, Object memoryId) {
        String blockReason = check(request, memoryId);
        if (blockReason != null) {
            return blockReason;
        }
        return delegate.execute(request, memoryId);
    }

    /**
     * 连击判定与登记：返回 null=放行（已登记本次执行）；非 null=拦截（返回给模型的指引文本）。
     * compute 原子更新，同一会话的工具执行天然串行（langchain4j 工具循环单线程），无竞态窗口。
     */
    private String check(ToolExecutionRequest request, Object memoryId) {
        if (request == null || memoryId == null) {
            return null;
        }
        String session = String.valueOf(memoryId);
        String signature = request.name() + "\u0000" + normalizeArgs(request.arguments());
        long now = clock.getAsLong();
        int count = streaks.compute(session, (k, prev) -> {
            if (prev == null || !prev.signature().equals(signature) || now - prev.lastAt() > STREAK_WINDOW_MS) {
                return new Streak(signature, 1, now);
            }
            return new Streak(signature, prev.count() + 1, now);
        }).count();
        if (count <= MAX_IDENTICAL_CALLS) {
            return null;
        }
        log.warn("工具重复调用熔断: session={} tool={} count={} args={}",
                session, request.name(), count, abbreviate(request.arguments()));
        if (count > MAX_IDENTICAL_CALLS + ABORT_AFTER_BLOCKED) {
            // 升级终止：引导已给足 4 次，模型仍原样重发——连击状态一并清零，给续跑/重试留干净起点
            streaks.remove(session);
            log.error("工具重复调用熔断升级（终止回合）: session={} tool={} count={}",
                    session, request.name(), count);
            throw new top.dddpeter.himate.llm.ToolLoopAbortedError(request.name(), count);
        }
        return blockGuidance(request.name(), count);
    }

    /** 拦截指引（与 {@link McpToolGuard} 口径一致：讲原因 + 给出路，不把模型晾在原地）。 */
    static String blockGuidance(String toolName, int count) {
        return "【重复调用熔断】工具「" + toolName + "」以完全相同的参数连续第 " + count
                + " 次调用，已被拦截：前几次执行结果完全相同，原样重发不会带来新信息。请按顺序换路："
                + "①检查并修正参数本身的问题（如日期格式不兼容、路径写法、查询条件恒空）；"
                + "②迅速改用其他工具或命令达成同一目标；"
                + "③必要时自己写脚本获取；"
                + "④若所有办法都不奏效，停止尝试，基于已有信息直接收尾作答，向用户如实说明未能获取的部分。"
                + "不要再次发送完全相同的调用。";
    }

    /**
     * 签名参数归一：JSON 感知——解析后紧凑序列化（排版/转义/键序差异归一，字符串值内的
     * 空白原样保留不误伤；解析失败回退剥空白折叠）。只做单空格折叠时 `{ "a" : 1 }` 与
     * `{"a":1}` 会被判成不同签名，模型换排版重放即绕过熔断（单测参数空白归一实证）。
     */
    static String normalizeArgs(String args) {
        if (args == null || args.isBlank()) {
            return "";
        }
        try {
            Object parsed = com.alibaba.fastjson2.JSON.parse(args);
            return com.alibaba.fastjson2.JSON.toJSONString(parsed);
        } catch (Exception e) {
            return args.strip().replaceAll("\\s+", " ");
        }
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }
}
