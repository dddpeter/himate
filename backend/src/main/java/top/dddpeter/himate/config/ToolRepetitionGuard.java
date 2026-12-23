package top.dddpeter.himate.config;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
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
 * <p>2026-12-11 三轮失效修复（会话 1796989600269-5t7sc2：单轮 48 次工具调用，同一条
 * `mvn test -Dtest=X` 换了 20+ 种写法重发）——三个漏洞同时存在才导致熔断完全哑火：
 * <ol>
 *   <li><b>换包装即换签名</b>：`cd D:\x &amp;&amp; cmd`、`cd "D:\x" &amp;&amp; cmd`、
 *       `powershell -Command "cd 'D:\x'; cmd"`、加 `-q`/`-X`/`| Out-File`/`| Tee-Object`
 *       在旧签名里是不同工具调用，各自 count=1 永不达标。现由 {@link #commandFamily}
 *       把 shell 外壳、cd 前缀、输出整形管道剥掉后归并成「同一条命令」。</li>
 *   <li><b>结果指纹含易变 token</b>：executeCommand 返回文本含 `durationMs: 1234`，
 *       每次执行 hashCode 都不同 → identicalStreak 永远到不了 2 → 唯一能兜底的弱熔断
 *       也失效。现由 {@link #fingerprint} 剥掉耗时/时间戳再比。</li>
 *   <li><b>交错重放重置计数</b>：模型 A→B→A→B（测试→读报告→测试→读报告）交替重放，
 *       旧实现「连续同签名」口径被任何穿插的不同调用清零。现改为<b>时间窗内按签名累计</b>
 *       （{@link #STREAK_WINDOW_MS} 内累计，不再因穿插重置）。</li>
 * </ol>
 *
 * <p>语义细节：
 * <ul>
 *   <li>窗口口径：{@link #STREAK_WINDOW_MS} 内同签名调用累计计数，中间穿插其他调用<b>不重置</b>
 *       ——交错重放照拦；超窗（跨回合问同一个问题，分钟级间隔）才视为新一轮意图。</li>
 *   <li>结果指纹：连击只按<b>真实执行结果实质相同</b>累加——「改了代码重跑同一命令」的
 *       编辑-测试循环结果实质每次不同，永不误拦；死循环（结果恒空/恒同）照拦。</li>
 *   <li>弱熔断兜底 {@link #ABORT_COUNT_HARD_LIMIT}：同签名窗口内序数爆表即终止，
 *       与指纹无关——输出含无法归一化的抖动 token 时靠这条硬上限兜住。</li>
 *   <li>拦截计数继续累加：模型无视指引继续重发，继续拦（不再产生真实执行）。</li>
 *   <li>跨会话隔离：状态按 chatMemoryId（= sessionId）隔离，per-provider 实例——同步/流式/
 *       研究链路各自的 provider 各自计数，单回合只会走其中一条链路，互不串扰。</li>
 * </ul>
 *
 * <p>接入点：{@link McpFirstToolProvider#provideTools} 对全部工具（内置 + MCP）统一包一层，
 * MCP 工具包在 {@link McpToolGuard} 外侧（拦截优先于执行，熔断的调用不产生真实网络/子进程开销）。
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
    /** 单会话跟踪签名上限（LRU）：跨签名状态现在是按签名分桶的字典，长会话里模型会试
     *  很多种写法，不设界会无界增长——32 条足够覆盖一个回合内的全部重放变体。 */
    static final int MAX_SIGNATURES_PER_SESSION = 32;
    /** 轮询类工具（结果随时间变化是正常语义，同参重查不是死循环）：不参与弱熔断硬上限，
     * 只受「同结果连击」熔断约束。2026-12-18 实证：checkJob 查后台构建任务，90s 窗内查到
     * 第 11 次撞 ABORT_COUNT_HARD_LIMIT 被硬终止——「仍在运行，已等待 N 秒」每次 N 都变，
     * 指纹永远不同，弱熔断反而成了唯一触发路径。 */
    static final java.util.Set<String> POLLING_TOOLS = java.util.Set.of("checkJob");

    /** 单签名连击状态：同签名出现序数 + 最近时刻 + 同结果连击数 + 最近结果指纹。 */
    private record Streak(int count, long lastAt, int identicalStreak, String lastResultHash) {
    }

    private final ToolExecutor delegate;
    /** 会话 → (签名 → 连击状态)。按签名分桶 + 窗口内累计：交错重放（A→B→A）不再重置计数。 */
    private final Map<String, Map<String, Streak>> streaks = new ConcurrentHashMap<>();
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
        int identical = recordResult(session, signature, now, result.resultText());
        return adviseIfRepeating(result, request, identical);
    }

    /**
     * 建议式提醒（拦截前的缓冲带）：同签名第 {@link #MAX_IDENTICAL_CALLS} 次拿到相同结果时
     * 本次照常放行，只在结果尾部附一段提醒——下一次同参调用就会被拦截。弱模型可能无视，
     * 所以只是缓冲不是防线；防线仍是拦截与熔断。
     */
    private ToolExecutionResult adviseIfRepeating(ToolExecutionResult result, ToolExecutionRequest request,
                                                  int identical) {
        if (identical != MAX_IDENTICAL_CALLS || looksLikeJson(result.resultText())) {
            return result;
        }
        return ToolExecutionResult.builder()
                .isError(result.isError())
                .resultText(result.resultText() + "\n\n" + repeatAdvice(request.name()))
                .build();
    }

    static String repeatAdvice(String toolName) {
        return "【重复调用提醒】工具「" + toolName + "」以相同参数连续调用且结果相同。"
                + "请先分析上一次结果：任务未完成就换方法或换参数，不要原样重发；再次原样重发将被拦截。";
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
        int identical = recordResult(session, signature, now, result);
        return identical == MAX_IDENTICAL_CALLS && !looksLikeJson(result)
                ? result + "\n\n" + repeatAdvice(request.name()) : result;
    }

    /** JSON 结果（模型/下游会解析）不追加提醒文本，否则整段结果解析失败；防线仍是下一次拦截。 */
    static boolean looksLikeJson(String text) {
        if (text == null) {
            return false;
        }
        String t = text.strip();
        return t.startsWith("{") || t.startsWith("[");
    }

    /**
     * 签名：executeCommand 走「命令族」归一（换 shell 外壳/引号/cd 前缀/输出管道算同一条命令），
     * 其余工具走 JSON 参数归一。归一只影响<b>计数口径</b>，不改变实际执行的命令。
     */
    private String signature(ToolExecutionRequest request) {
        String name = request.name() == null ? "" : request.name();
        if ("executeCommand".equals(name)) {
            return name + "\u0000" + commandFamily(request.arguments());
        }
        return name + "\u0000" + normalizeArgs(request.arguments());
    }

    /** 拆 executeCommand 的 command 参数做命令族归一；解析失败回退 JSON 归一（保守：不误归并）。 */
    static String commandFamily(String args) {
        String command = null;
        try {
            Object parsed = com.alibaba.fastjson2.JSON.parse(args == null ? "" : args);
            if (parsed instanceof com.alibaba.fastjson2.JSONObject obj) {
                command = obj.getString("command");
            }
        } catch (Exception ignored) {
            // 非 JSON / 非法 JSON：交给 normalizeArgs 兜底
        }
        if (command == null) {
            return normalizeArgs(args);
        }
        return normalizeCommand(command);
    }

    /**
     * 命令主体归一（包内可见供单测）：剥掉「同一条命令的不同外壳」——
     * powershell/cmd 包装、包裹引号、cd 前缀、stderr 重定向、输出整形管道，
     * 再抹平引号与空白差异。目的只有一个：模型换写法重发时签名不变，熔断才数得出来。
     *
     * <p>注意保留命令主体的参数差异（`-q`/`-X`/`-Dtest=...`）——那是模型真实的换路尝试，
     * 该按新签名放行；只把纯外壳差异归并。
     */
    static String normalizeCommand(String command) {
        if (command == null) {
            return "";
        }
        String s = command.trim();
        // 1. 外层 shell 包装：powershell -Command "..." / pwsh -Command "..." / cmd /c "..."
        s = s.replaceAll("(?i)^(?:powershell|pwsh)(?:\\.exe)?\\s+-command\\s+", "");
        s = s.replaceAll("(?i)^cmd(?:\\.exe)?\\s+/c\\s+", "");
        // 2. 包装留下的首尾引号
        s = stripWrappingQuotes(s);
        // 3. cd 前缀（cd X && / cd 'X'; / cd "X" ;）——工作目录差异不改变「跑的是哪条命令」
        s = s.replaceAll("(?i)^cd\\s+(?:\"[^\"]*\"|'[^']*'|\\S+)\\s*(?:&&|;)\\s*", "");
        // 4. stderr 合并与输出整形管道（tail/head/Out-File/Select-String/Tee-Object/Sort-Object…）
        s = s.replaceAll("\\s*2>&1\\s*", " ");
        s = s.replaceAll("(?i)\\s*\\|\\s*(?:tail|head|out-file|out-string|select-string|tee-object|"
                + "sort-object|select-object|write-host|more)\\b.*$", " ");
        // 5. 引号与空白归一：-DargLine='x' 与 -DargLine=x 是同一参数
        s = s.replace("'", "").replace("\"", "");
        return s.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
    }

    private static String stripWrappingQuotes(String s) {
        if (s.length() < 2) {
            return s;
        }
        char first = s.charAt(0);
        char last = s.charAt(s.length() - 1);
        if ((first == '"' || first == '\'') && first == last) {
            return s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    /**
     * 重放预测：窗口内同签名累计达到 {@link #MAX_IDENTICAL_CALLS} 轮且结果指纹相同 → 本次
     * 同参调用预判为重放，拦截（不再产生真实执行）。指纹在<b>真实执行后</b>由
     * {@link #recordResult} 记录——执行前只读，同一会话的工具执行天然串行
     * （langchain4j 工具循环单线程），无竞态窗口。
     * 拦截时同签名序数（count）继续累加，升级终止口径不变。
     */
    private String predictReplay(String session, String signature, ToolExecutionRequest request, long now) {
        Map<String, Streak> sigs = sigsOf(session);
        int count;
        int identical;
        synchronized (sigs) {
            Streak prev = sigs.get(signature);
            boolean inWindow = prev != null && now - prev.lastAt() <= STREAK_WINDOW_MS;
            count = inWindow ? prev.count() + 1 : 1;
            identical = inWindow ? prev.identicalStreak() : 0;
            String lastHash = inWindow ? prev.lastResultHash() : "";
            sigs.put(signature, new Streak(count, now, identical, lastHash));
        }
        boolean replay = identical >= MAX_IDENTICAL_CALLS;
        if (!replay) {
            // 弱熔断兜底（复审 Y2）：指纹没到拦线但同签名序数已爆表（易变输出死循环）——
            // 与指纹无关地硬终止，给续跑/换路留干净起点
            if (count > ABORT_COUNT_HARD_LIMIT && !POLLING_TOOLS.contains(request.name())) {
                forget(session, signature);
                log.error("工具重复调用熔断升级（弱熔断终止回合，结果指纹不同也拦）: session={} tool={} count={}",
                        session, request.name(), count);
                throw new top.dddpeter.himate.llm.ToolLoopAbortedError(request.name(), count);
            }
            return null;
        }
        log.warn("工具重复调用熔断: session={} tool={} count={} args={}",
                session, request.name(), count, abbreviate(request.arguments()));
        if (count > MAX_IDENTICAL_CALLS + ABORT_AFTER_BLOCKED && !POLLING_TOOLS.contains(request.name())) {
            // 升级终止：引导已给足 4 次，模型仍原样重发——连击状态一并清零，给续跑/重试留干净起点
            forget(session, signature);
            log.error("工具重复调用熔断升级（终止回合）: session={} tool={} count={}",
                    session, request.name(), count);
            throw new top.dddpeter.himate.llm.ToolLoopAbortedError(request.name(), count);
        }
        return blockGuidance(request.name(), count);
    }

    /** 真实执行后记结果指纹：与上次同签名结果实质相同 → 连击 +1；结果不同（换思路/修复生效）→ 重置 1。返回连击数。 */
    private int recordResult(String session, String signature, long now, String resultText) {
        String hash = fingerprint(resultText);
        Map<String, Streak> sigs = sigsOf(session);
        synchronized (sigs) {
            Streak p = sigs.get(signature);
            if (p == null) {
                sigs.put(signature, new Streak(1, now, 1, hash));
                return 1;
            }
            boolean same = hash.equals(p.lastResultHash());
            int identical = same ? p.identicalStreak() + 1 : 1;
            sigs.put(signature, new Streak(p.count(), now, identical, hash));
            return identical;
        }
    }

    /** 取会话的签名分桶（LRU 限界，防长会话无界增长）。 */
    private Map<String, Streak> sigsOf(String session) {
        return streaks.computeIfAbsent(session, k -> Collections.synchronizedMap(
                new LinkedHashMap<>(16, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<String, Streak> eldest) {
                        return size() > MAX_SIGNATURES_PER_SESSION;
                    }
                }));
    }

    private void forget(String session, String signature) {
        Map<String, Streak> sigs = streaks.get(session);
        if (sigs != null) {
            sigs.remove(signature);
        }
    }

    /**
     * 结果指纹（包内可见供单测）：剥掉执行耗时/时间戳这类<b>每次都变但不含信息量</b>的
     * token 再比。不剥的话 executeCommand 返回里的 `durationMs: 1234` 让所有结果 hashCode
     * 都不同，确定性重放的死循环永远到不了拦截线（2026-12-11 实证：同一空输出重放 20 次）。
     */
    static String fingerprint(String resultText) {
        if (resultText == null) {
            return "";
        }
        String s = resultText
                .replaceAll("durationMs:\\s*\\d+", "durationMs:*")
                .replaceAll("\\b\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d+)?", "TS")
                .replaceAll("\\b\\d+(?:\\.\\d+)?ms\\b", "*ms")
                .replaceAll("(已等待|等待了|waited)\\s*\\d+\\s*秒", "$1*N秒");
        return String.valueOf(s.hashCode());
    }

    /** 拦截指引（与 {@link McpToolGuard} 口径一致：讲原因 + 给出路，不把模型晾在原地）。 */
    static String blockGuidance(String toolName, int count) {
        return "【重复调用熔断】工具「" + toolName + "」以实质相同的参数连续第 " + count
                + " 次调用（换引号、加 cd 前缀、套 powershell、加重定向或管道尾巴都算同一条命令），"
                + "已被拦截：前几次执行结果相同，重发不会带来新信息。请按顺序换路："
                + "①检查并修正参数本身的问题（如 shell 语法、路径写法、编码、超时）；"
                + "②迅速改用其他工具或命令达成同一目标；"
                + "③必要时自己写脚本获取；"
                + "④若所有办法都不奏效，停止尝试，基于已有信息直接收尾作答，向用户如实说明未能获取的部分。"
                + "不要再发送实质相同的调用。";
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
