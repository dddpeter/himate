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
 * 工具重复调用熔断（2026-12-08 飞书死循环事故）：同一会话内<b>工具名+参数完全相同且连击结果
 * 完全相同</b>的调用连续超过 {@link #MAX_IDENTICAL_CALLS} 轮即不再执行，改写为带行动指引的
 * 结构化错误——模型拿到的结果一样，再执行也不会变，原地重试只会烧轮数预算。
 *
 * <p>事故样本：`git log --since="2026-12-08 00:00" | wc -l` 在该环境恒返回空，模型连发
 * 52+ 次同参调用，chat 链路轮数预算（默认 200）远未触顶，压缩摘要都写出「勿再循环重试」
 * 后压缩完接着循环。轮数预算是「总量闸」，本守卫是「重放闸」。2026-12-09 二次实证：拦截
 * 文案对弱模型完全免疫（count 涨到 32 循环不灭）——拦截满 {@link #ABORT_AFTER_BLOCKED} 次
 * 即抛 {@link top.dddpeter.himate.llm.ToolLoopAbortedError} 硬终止回合（Error 穿透
 * langchain4j 的 catch(Exception)，由 HiMateService 按 REPEAT_LOOP_ABORTED 收口）。
 *
 * <p>语义细节：
 * <ul>
 *   <li>「连续」口径：中间穿插任何不同签名（换工具/换参数）即重置计数——允许模型
 *       「换着试」，只拦 byte 级原样重放；签名按参数文本剥空白+键序归一比对（同内容
 *       不同排版/键序算同一签名）。</li>
 *   <li>结果指纹（2026-12-09 评审黄档）：连击只按<b>真实执行结果相同</b>累加——
 *       「改了代码重跑同一命令」的编辑-测试循环结果每次都不同，永不误拦；死循环
 *       （结果恒空/恒同）照拦。拦截文案的「前几次执行结果完全相同」由指纹保证为真。</li>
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

    /** 同参同结果连击放行上限：连续 2 轮真实执行结果完全相同后，第 3 轮起拦截。 */
    static final int MAX_IDENTICAL_CALLS = 2;
    /** 引导放弃阈值：拦截后模型仍原样重发达该次数（count 超过 MAX_IDENTICAL_CALLS +
     * ABORT_AFTER_BLOCKED）即抛 {@link ToolLoopAbortedError} 终止回合——2026-12-09 实证
     * 弱模型对拦截文案完全免疫（count 一路涨到 32），纯文本引导灭不了循环。 */
    static final int ABORT_AFTER_BLOCKED = 4;
    /** 连击时间窗：超窗视为新一轮意图（跨回合不误伤），窗内照常累加。 */
    static final long STREAK_WINDOW_MS = 90_000L;
    /** 弱熔断兜底（复审 Y2）：同签名序数超过该值即升级终止，<b>与结果指纹无关</b>——
     * 指纹只拦「确定性重放」，输出含易变 token（时间戳/进度计数/抖动毫秒数）的死循环
     * identicalStreak 永远到不了 2，靠这条硬上限兜住（编辑-测试循环每轮有真实执行耗时
     * 且结果真不同，90s 窗内到不了 10 次，不误伤）。 */
    static final int ABORT_COUNT_HARD_LIMIT = 10;

    /** 单会话连击状态：上次签名 + 同签名出现序数 + 最近时刻 + 连续同结果轮数 + 最近结果指纹。 */
    private record Streak(String signature, int count, long lastAt, int identicalStreak, String lastResultHash) {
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
        if (memoryId == null || request == null) {
            return delegate.executeWithContext(request, context);
        }
        String session = String.valueOf(memoryId);
        String signature = signature(request);
        long now = clock.getAsLong();
        String blockReason = predictReplay(session, signature, request, now);
        if (blockReason != null) {
            return ToolExecutionResult.builder().isError(true).resultText(blockReason).build();
        }
        ToolExecutionResult result = delegate.executeWithContext(request, context);
        recordResult(session, signature, now, result.resultText());
        return result;
    }

    @Override
    public String execute(ToolExecutionRequest request, Object memoryId) {
        if (memoryId == null || request == null) {
            return delegate.execute(request, memoryId);
        }
        String session = String.valueOf(memoryId);
        String signature = signature(request);
        long now = clock.getAsLong();
        String blockReason = predictReplay(session, signature, request, now);
        if (blockReason != null) {
            return blockReason;
        }
        String result = delegate.execute(request, memoryId);
        recordResult(session, signature, now, result);
        return result;
    }

    private String signature(ToolExecutionRequest request) {
        return request.name() + "\u0000" + normalizeArgs(request.arguments());
    }

    /**
     * 重放预测：连续 {@link #MAX_IDENTICAL_CALLS} 轮同签名且结果指纹相同 → 本次同参调用
     * 预判为重放，拦截（不再产生真实执行）。指纹在<b>真实执行后</b>由 {@link #recordResult}
     * 记录——执行前只读，同一会话的工具执行天然串行（langchain4j 工具循环单线程），无竞态窗口。
     * 拦截时同签名序数（count）继续累加，升级终止口径不变。
     */
    private String predictReplay(String session, String signature, ToolExecutionRequest request, long now) {
        Streak prev = streaks.get(session);
        boolean replay = prev != null && prev.signature().equals(signature)
                && now - prev.lastAt() <= STREAK_WINDOW_MS
                && prev.identicalStreak() >= MAX_IDENTICAL_CALLS;
        int count = streaks.compute(session, (k, p) -> {
            if (p == null || !p.signature().equals(signature) || now - p.lastAt() > STREAK_WINDOW_MS) {
                return new Streak(signature, 1, now, 0, "");
            }
            return new Streak(signature, p.count() + 1, now, p.identicalStreak(), p.lastResultHash());
        }).count();
        if (!replay) {
            // 弱熔断兜底（复审 Y2）：指纹没到拦线但同签名序数已爆表（易变输出死循环）——
            // 与指纹无关地硬终止，给续跑/换路留干净起点
            if (count > ABORT_COUNT_HARD_LIMIT) {
                streaks.remove(session);
                log.error("工具重复调用熔断升级（弱熔断终止回合，结果指纹不同也拦）: session={} tool={} count={}",
                        session, request.name(), count);
                throw new top.dddpeter.himate.llm.ToolLoopAbortedError(request.name(), count);
            }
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

    /** 真实执行后记结果指纹：与上次同签名结果相同 → 连击 +1；结果不同（换思路/修复生效）→ 重置 1。 */
    private void recordResult(String session, String signature, long now, String resultText) {
        // ponytail: 结果指纹用 hashCode 而非全量文本——碰撞概率对「拦不拦」判定可忽略，省内存；误拦代价是多付一次真实执行
        String hash = String.valueOf(resultText == null ? "" : resultText.hashCode());
        streaks.compute(session, (k, p) -> {
            if (p == null || !p.signature().equals(signature) || now - p.lastAt() > STREAK_WINDOW_MS) {
                return new Streak(signature, 1, now, 1, hash);
            }
            boolean same = hash.equals(p.lastResultHash());
            return new Streak(signature, p.count(), now, same ? p.identicalStreak() + 1 : 1, hash);
        });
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
     * `{"a":1}` 会被判成不同签名，模型换排版重放即绕过熔断（单测参数空白归一实证）；
     * 键序同理——fastjson2 JSONObject 保插入序，不按 key 排序则键序漂移即绕过
     * （评审黄档实测），SortMapEntriesByKeys 修平。
     */
    static String normalizeArgs(String args) {
        if (args == null || args.isBlank()) {
            return "";
        }
        try {
            Object parsed = com.alibaba.fastjson2.JSON.parse(args);
            return com.alibaba.fastjson2.JSON.toJSONString(parsed,
                    com.alibaba.fastjson2.JSONWriter.Feature.SortMapEntriesByKeys);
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
