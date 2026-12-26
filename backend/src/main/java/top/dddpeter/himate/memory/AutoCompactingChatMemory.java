package top.dddpeter.himate.memory;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.dddpeter.himate.llm.MessageSanitizer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

/**
 * 自动压缩会话记忆（增量折叠，算法吸收自 billion-context/acp-kernel）：窗口头部维护若干条
 * 「折叠摘要块」，每次只把「上次折叠以来的新增量」摘要成一条新块追加到块序列尾部，
 * 尾部保留最近 KEEP_RECENT 条原文；旧块终身不再重压，单次摘要输入恒小（根治大输入摘要超时）。
 *
 * <p>对比 MessageWindowChatMemory 的按条数硬丢（失忆），本实现丢内容前先浓缩；被压缩的原文
 * 整段归档进 {@link MemoryCheckpointStore}（检查点），模型可用 {@link HistoryRecallTools}
 * 回头查细节。长期事实仍由 userMemoryTools 链路写 ~/.himate/MEMORY.md，两者互补。
 *
 * <p>触发时机（水位只吃模型真实用量，本地绝不盲估）：每轮 HTTP 调用完成后，编排层把该轮
 * 真实 input+output token 经 {@link #updateRealUsage(long)} 注入为「压力锚点」（触发压缩/降级；cache
 * 不加——OpenAI 口径 cached 是 input 子集）。锚点 ≥ 有效阈值（档案窗口 ×
 * {@link #COMPACT_CONTEXT_RATIO}，未配窗口回退兜底值）即折叠；条数超线同样触发。无锚点
 * （0=未知，如启动首轮回传缺失）不触发，靠条数线与 reactive 链路兜底。折叠/降级成功后锚点
 * 清零——旧锚已不描述压缩后的上下文，等下一轮真实上报再武装（防每 60s 空折）。框架每次调
 * 模型前都会 add（工具结果、新用户消息），所以折叠一定赶在下一次模型请求之前完成。摘要失败
 * 则保留原窗口并指数退避（60s 起步封顶 30 分钟），失败原因落 COMPACT_FAIL 检查点；增量
 * 不足时跳过（防「摘要摘要」空转）。摘要调用优先流式（GLM 等网关同步大输入必超时），流式
 * 超时但已回流足够字数时采用部分摘要。窗口恒含 user 消息（Anthropic 类严格提供方要求）
 * 由保留区钳制保证：keepFromFor 恒把保留区起点钳到当前回合起点（含 pending 问答链），
 * 无需逐字钉首条。
 *
 * <p>provider 明确报上下文超限（{@link #markContextOverflow}）时下一次 add 无条件强制折叠
 * （绕过退避与冷却）——估算器一概不信，provider 的 400 才是唯一权威水位；压缩成功后信号清除。
 *
 * <p>占位降级（驱逐的第二道闸）：真实锚点越过窗口 × {@link #DEGRADE_CEILING_RATIO} 时，把
 * 当前回合之前的工具结果按体量（字符数）降序整批替换为占位提示（消息槽保留，配对不破；原文
 * 归档为 DEGRADE 检查点）。纯本地操作、不依赖摘要成败——摘要持续失败退避期间由它扛住水位，
 * 打破「窗口膨胀 → 摘要输入更大 → 更必超时」的死亡螺旋。占位文本本身即 tombstone，模型知道
 * 有内容被归档、知道用 recallHistory 找回。兜底硬裁（条数超限）保护全部 UserMessage——
 * 任务意图永不静默整删。
 *
 * <p>工具调用序列（AiMessage+toolRequests → ToolExecutionResultMessage）不跨压缩边界切开。
 * 缺 id 的工具调用/结果在 add 时就地补齐，恢复历史与 LLM 失败后可用 {@link #sanitize()}
 * 修复畸形序列（详见 {@link MessageSanitizer}），避免会话被「messages 参数非法」类错误卡死。
 */
public class AutoCompactingChatMemory implements ChatMemory {

    private static final Logger log = LoggerFactory.getLogger(AutoCompactingChatMemory.class);

    /**
     * 兜底硬上限（条数，含 system）：压缩失败/滞后时的最后防线。
     * 400 而非 200：工具密集型编码会话（每轮 readFile/grep/executeCommand 数条）条数涨得远快于
     * token——1M 窗口模型的 token 线（窗口×0.6=60 万 tok）实测不可达，水位只到 13-16 万，条数线
     * 成了唯一触发门；200 条上限 + 160 条触发线让单会话 3.6h 内折 25 次（2026-12-24 会话
     * 1798075146630-b6uud7 实测，纯摘要耗时约 25 分钟）。抬到 400 后单次折叠体量翻倍、
     * 折叠总次数减半（摘要总字符量随之减少，因每块上限被 SUMMARY_MAX_CHARS 封顶）。
     * 中小窗口模型不受影响：token 线先到（按实测 700 tok/条，128K 窗口约 112 条、256K 约 225 条），
     * 400 条这刀只在 1M 级大窗口下才真正起作用。
     */
    static final int HARD_MAX_MESSAGES = 400;
    /**
     * contextWindow 探测失败时的兜底窗口（256K），供 compactThreshold/degradeCeiling 按比例联动。
     * 往大了估、不往小了估：偏小会让大窗口模型 2.4 万 tok 就折叠（上午事故模型 agnes-3.0-flash
     * 实际 524288 窗口，40K 兜底只用了 5% 就开始折）；偏大的风险（真实窗口小于兜底撞 400）
     * 由 overflow 恢复链路兜住——provider 400 → markContextOverflow 强制折叠 + 重试。
     * 需要精确值时用 agent.memory.compaction-overrides 按档案覆盖。
     */
    public static final long FALLBACK_CONTEXT_WINDOW = 256_000L;
    /**
     * 保留区最近原文预算（Pi 风格 keepRecentTokens=12K，单位 token、按 4 字符/token 换算成
     * 字符预算使用——纯选择启发式，非计费换算）：从尾部往前累计到预算，之前的全折叠。防止
     * 「按条数 KEEP_RECENT=8 但其中 2 条是 100KB+ readFile 输出 → 保留区就撑爆窗口」的问题
     * （2026-12-12 事故实证：压缩后估算仍 210K，实际 634K）。
     */
    static final int KEEP_RECENT_TOKENS = 12_000;
    /** 保留区预算的字符换算系数：token 预算 × 该值 = 字符预算（选择启发式，非计费换算）。 */
    static final int CHARS_PER_BUDGET_TOKEN = 4;
    /** 保留区条数兜底上限：token 预算失效（比如单条 readFile 就 50K token 突破预算）时退回按条数，
     *  确保极端场景也能继续折叠而不是永远卡在"起点等于 list.size()"。 */
    static final int KEEP_RECENT = 8;
    /** legacy 展示估算常数：每条消息固定开销（正文走 {@link ChatMessageText#tokenEstimate}）。仅展示口径，禁止参与任何决策。 */
    static final int PER_MESSAGE_OVERHEAD = 8;
    /** 单块摘要输入字符预算（超出分块，防摘要请求自身爆窗）。30K 字符流式 ~10-20s 级回完，240s 总限下 10 块并行从容。 */
    static final int SUMMARY_INPUT_CHARS = 30_000;
    /**
     * 单块摘要的字数上限（注意是**每块**，不是整段合计）：折叠区按 CJK 口径 ~1 token/字，
     * 增量 5 万时旧上限 3000 字保留率只有 6%，摘要丢细节直接导致模型重复调查；8000 字 →
     * 16%，中等增量（增量/4 口径）不受影响。下限 400 不变。
     * 别往上抬：实际每块上限 = min(本值, 整段增量 tok/4)。分块数随增量线性增长，但每块的实际
     * 上限由本值封顶，所以摘要总量 ≈ 块数 × 8000——本值翻倍会让摘要总量直接翻倍，
     * 30 万字符折叠区能摘出 16 万字（53%），摘要几乎不比原文小，压缩失去意义（2026-12-24 回滚）。
     */
    static final int SUMMARY_MAX_CHARS = 8_000;
    /**
     * 单次压缩最多做几块摘要：首块（含上一轮摘要）+ 最近的若干块；中间的块只归档不进摘要。
     * 10 而非 6：条数线抬到 320 后折叠区按 200 条、每块 30K 字符上限算约 6-9 块
     * （实测单次折叠区 5-16 万字符、最多 166 条），6 块会把较大的折叠区尾部切掉，
     * 只归档不进摘要 → 模型看不到就会重复调查。10 块覆盖到 30 万字符。
     */
    static final int MAX_SUMMARY_CHUNKS = 10;
    /**
     * 占位降级触发线占模型上下文窗口的比例：真实用量锚点越过即把旧工具输出整批降级为占位提示。
     * 纯本地操作、不依赖摘要成败——摘要持续失败退避期间由它扛住水位，打破
     * 「窗口膨胀 → 摘要输入更大 → 更必超时」的死亡螺旋（2026-12-06 事故实证）。
     */
    static final double DEGRADE_CEILING_RATIO = 0.85;
    /** 占位文本识别前缀：降级规划跳过已占位的消息；硬裁归档跳过占位消息（原文已归档过）。 */
    static final String DEGRADE_MARK = "【工具输出已归档】";
    /** 部分摘要最低字数：流式超时但已回流超过该值时采用部分文本，不全盘作废。 */
    static final int MIN_PARTIAL_SUMMARY_CHARS = 200;
    static final String PARTIAL_SUMMARY_TAIL =
            "\n（摘要因超时不完整，被摘要原文已归档为检查点，需要细节时调用 recallHistory 工具检索）";
    /** 摘要失败后的基础冷却期：指数退避起步值（第 n 次连续失败冷却 base*2^(n-1)，封顶 {@link #MAX_COMPACT_BACKOFF_MS}）。 */
    static final long COMPACT_FAILURE_BACKOFF_MS = 60_000L;
    /** 指数退避上限：摘要模型持续不可用时最多半小时试一次，别整晚空烧。 */
    static final long MAX_COMPACT_BACKOFF_MS = 30 * 60 * 1000L;
    /** 非失败空转（摘要区只剩旧摘要）的小冷却：纯防抖，别每条 add 都空转一遍。 */
    static final long SKIP_COOLDOWN_MS = 5_000L;
    /** 成功压缩后的最小间隔：窗口再超阈值也至多每分钟压缩一次（治"每轮都摘要"的频率 complaint）。 */
    static final long SUCCESS_COOLDOWN_MS = 60_000L;
    /**
     * 压缩触发线占模型上下文窗口的比例：留足输出 token + 工具 schema + system 的余量。
     * 锚点是模型返回的真实用量（误差只剩比例余量本身），但仍留出输出与 schema 空间。
     */
    static final double COMPACT_CONTEXT_RATIO = 0.6;
    /**
     * 压缩触发的条数线（0.8×硬上限）：token 线（窗口×比例）在超大窗口模型上数学上不可达——
     * 1M 窗口的 0.6 线是 60 万 tok，而工具密集型会话的实际水位只到 13-16 万 tok（2026-12-24
     * 会话 1798075146630-b6uud7 实测），条数线成了唯一触发门；200 条上限时几乎每次都在
     * 「总 160 条」触发。条数到线也必须触发摘要压缩。
     */
    static final int COMPACT_TRIGGER_MESSAGES = (int) Math.round(HARD_MAX_MESSAGES * 0.8);
    /**
     * 单块摘要的时间上限（**每块各给满**，不是全部分块合计）。压缩在 {@code add()} 里同步执行、
     * 挡着下一次模型请求，摘要模型迟迟不回时不能让整轮聊天跟着等：超时按压缩失败处理
     * （窗口不动、退避后再试）。分块并行执行，墙钟 ≈ 最慢单块而非累加。
     * 取值要小于前端 SSE 的 5 分钟超时。240s：trae-cn/glm-5.3-flash 实测单块摘要 47~90s，
     * 120s 时大增量第三块必超时→退避重试循环失败（2026-12-13 实证），放宽一倍留足余量。
     */
    static final long SUMMARY_TIMEOUT_MS = 240_000L;
    /** 停止信号轮询切片：等待摘要期间每隔这么久检查一次叫停，被停则立即让路。 */
    private static final long STOP_POLL_SLICE_MS = 500L;
    /**
     * 内层单块摘要调用线程池（仅同步兜底路径 {@code callSync} 用）：有界，避免超时后线程无限泄漏；
     * 队列满时拒绝（按摘要失败处理）。注意分块层用的是每次压缩新建的 {@code chunkExecutor}
     * （见下方 sumChunk 注释），不走本池——两层共用同一有界池会线程饥饿死锁
     * （外层任务占满池等内层出队，内层排队等外层释放，互等超时）。
     * 大小取 MAX_SUMMARY_CHUNKS 保证同步兜底路径单块不排队。
     */
    private static final int SUMMARY_POOL_SIZE = MAX_SUMMARY_CHUNKS;
    private static final int SUMMARY_QUEUE_CAPACITY = 16;
    private static final java.util.concurrent.ExecutorService SUMMARY_EXECUTOR =
            new java.util.concurrent.ThreadPoolExecutor(
                    SUMMARY_POOL_SIZE, SUMMARY_POOL_SIZE, 60L, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(SUMMARY_QUEUE_CAPACITY),
                    r -> {
                        Thread t = new Thread(r, "memory-summary");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    /** legacy 单条大摘要的头标记（旧机制产物）：折叠扫描识别为块，不重摘要（老会话零迁移兼容）。 */
    static final String SUMMARY_HEAD = "【历史对话摘要】以下是本会话较早对话的浓缩，作为背景知识使用";
    /** 折叠块消息头标记：窗口头部折叠块的识别前缀（块状态从消息列表本身推导，零持久化、零迁移）。 */
    static final String FOLD_BLOCK_HEAD = "【折叠摘要 #";

    private static final String FOLD_PROMPT = """
            请把以下 AI 助手对话记录浓缩为一段结构化摘要（折叠块），供后续对话作为背景知识使用。
            严格按以下小节输出（某项无内容写「无」，但不要省略小节标题），总长不超过 %d 字：
            【目标】用户要达成什么（任务扩张时合并新旧目标）
            【约束与偏好】用户明确提出的要求、禁忌、风格偏好
            【进度·已完成】已经落地的事，写清关键操作与结论
            【进度·进行中】压缩发生时正在做的事
            【进度·阻塞】未解决的问题、失败原因
            【关键决定】决定 + 一句话理由
            【下一步】按顺序列出接下来该做什么（接续时最要紧的一段，尽量具体）
            【关键上下文】文件路径、命令、数字、报错原文等可复用信息
            要求：精炼输出以加快生成——各小节内容用分号分隔的短语（电报体），不写长句、不复述原文、不解释；
            保留执行过的关键操作及其结果；忽略寒暄与重复内容；直接输出摘要正文，不要任何前后缀说明。

            【对话记录】
            %s""";

    /** 压缩进度事件（编排层转成 SSE notice）：phase ∈ compacting / compacted / compaction_failed / degraded。
     *  展示口径字段——前端把「为什么压缩」讲完整，避免把总量误当触发线：
     *  incrementTokens=本次折叠区字符数（degraded/failed 为 0）；contextWindow=档案窗口 token（0=未配）；
     *  gateTokens=恒 0（增长门已废弃，字段保留兼容前端）；reason=触发原因 token-line/count-line/manual/context-overflow（其余 null）。
     *  注意 estTokens 是展示水位（真实用量锚点优先、legacy 估算兜底），不参与任何决策。 */
    public record CompactionEvent(String phase, int messageCount, int estTokens,
                                  int keptCount, int estTokensAfter, int checkpointSeq,
                                  int incrementTokens, long contextWindow, long gateTokens, String reason) {}

    /** 压缩进度监听（可为 null）。 */
    @FunctionalInterface
    public interface CompactionListener {
        void onCompaction(CompactionEvent event);
    }

    /**
     * 计算保留区起点：token 预算优先（Pi 风格 keepRecentTokens=12K），条数兜底（KEEP_RECENT=8）。
     * useTokenBudget=false 时退回纯条数路径（contextWindow=null 场景）。两种路径都会向前扩保证
     * 工具序列不跨边界切开。
     */
    private static int recentStart(List<ChatMessage> list, int lowerBound, boolean useTokenBudget, int tokenBudget) {
        int start;
        if (useTokenBudget) {
            // 路径 1：按 token 预算（主路径，Pi 风格）
            int fromToken = tokenBudgetStart(list, lowerBound, tokenBudget);
            int fromCount = countBudgetStart(list, lowerBound, KEEP_RECENT);
            // 取更早的起点（更大的压缩区），确保水位最低
            start = Math.min(fromToken, fromCount);
        } else {
            // 路径 2：纯条数兜底（contextWindow=null，fixture 场景保持原有行为）
            start = countBudgetStart(list, lowerBound, KEEP_RECENT);
        }
        // 向前扩：保留区内任一 tool result 的请求仍在保留区外 → 边界前移直到请求入内
        while (start > lowerBound && hasOrphanResultBefore(list, start)) {
            start--;
        }
        return start;
    }

    /**
     * 按字符预算从尾部往前累计到上限，返回起点下标。token 预算 × {@link #CHARS_PER_BUDGET_TOKEN}
     * 换算成字符预算——纯选择启发式（文本体量排序），非计费换算，token ≠ 字符。
     */
    private static int tokenBudgetStart(List<ChatMessage> list, int lowerBound, int tokenBudget) {
        int budgetChars = tokenBudget * CHARS_PER_BUDGET_TOKEN;
        int total = 0;
        int start = list.size();
        for (int i = list.size() - 1; i >= lowerBound; i--) {
            total += ChatMessageText.textLength(list.get(i));
            if (total >= budgetChars) {
                start = i + 1;
                break;
            }
        }
        return start;
    }

    /** 按条数上限的起点（兜底）。 */
    private static int countBudgetStart(List<ChatMessage> list, int lowerBound, int keep) {
        return Math.max(list.size() - keep, lowerBound);
    }

    /** 保留区 [start, end) 内是否存在请求不在保留区内的 tool result。 */
    private static boolean hasOrphanResultBefore(List<ChatMessage> list, int start) {
        for (int i = start; i < list.size(); i++) {
            if (list.get(i) instanceof ToolExecutionResultMessage tr) {
                boolean requestInside = false;
                for (int j = start; j < i; j++) {
                    if (list.get(j) instanceof AiMessage am && am.toolExecutionRequests().stream()
                            .anyMatch(r -> r.id() != null && r.id().equals(tr.id()))) {
                        requestInside = true;
                        break;
                    }
                }
                if (!requestInside) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 最后一条 UserMessage 的下标（不含 system 区；没有则 -1）——当前回合的起点。 */
    private static int lastUserMessageIndex(List<ChatMessage> list) {
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i) instanceof UserMessage) {
                return i;
            }
        }
        return -1;
    }

    private final Object memoryId;
    private final UnaryOperator<ModelProfileRef> profileSupplier;
    /**
     * 兜底压缩阈值（token）：档案未配 contextWindow 时使用。档案有窗口时按
     * {@link #COMPACT_CONTEXT_RATIO} 动态取（见 {@link #effectiveThresholdTokens()}）。
     */
    private final double compactThresholdTokens;
    /** 检查点归档；为 null 时不归档（仅测试/兜底）。 */
    private final MemoryCheckpointStore checkpointStore;
    private final CompactionListener listener;
    private final AtomicBoolean compacting = new AtomicBoolean(false);
    private final AtomicReference<List<ChatMessage>> messages =
            new AtomicReference<>(new ArrayList<>());
    /** 冷却期截止时间（摘要/归档失败后置位，指数退避）；包级可见供单测模拟冷却过期。 */
    volatile long noCompactBeforeAt = 0L;
    /** 连续压缩失败次数（指数退避用；成功归零）。仅 compacting 标记持有线程触碰，无需原子类。 */
    private int consecutiveFailures = 0;
    /**
     * 提供方已判上下文超限（pi 式 overflow 兜底）：估算器对中文偏乐观，窗口看起来没越线时
     * 只有 provider 的 400 才暴露真实水位。置位后下一次 add 无条件按 token 线折叠一次，
     * 成功后清除；失败沿用既有指数退避节流，不会每轮重复烧摘要。
     */
    private volatile boolean contextOverflowSeen = false;
    /**
     * 真实用量锚点（token）：每轮 HTTP 调用后由编排层经 {@link #updateRealUsage(long)} 注入
     * 该轮真实 input+output（cache 不加——OpenAI 口径 cached 是 input 子集）。0 = 未知
     * （无锚不触发折叠/降级，靠条数线与 overflow 链路兜底）。本地估算一概不做——token ≠ 字符，
     * 唯有模型返回的用量可信。折叠/降级/清空后归零：旧锚不再描述压缩后的上下文。
     */
    private volatile long realContextTokens = 0;
    /**
     * 展示水位锚点（token，input-only）：上一轮请求瞬间的完整上下文（系统提示+工具定义+全部
     * 历史）——下一轮请求的 input 才包含 assistant 回复，把 output 计入水位会系统性高估，
     * input 贴窗 + 大 output 时 ContextRing 必然「超 100%」而真实可用上下文未必超。
     * 仅展示口径（estimatedTokens 优先读它），不参与压缩/降级任何决策；0=未知回退压力锚。
     */
    private volatile long displayContextTokens = 0;

    /**
     * 注入真实用量锚点（每轮 HTTP 调用完成后的 input+output 总量）。0 或负数忽略。
     * 由编排层调用：流式在 onIntermediateResponse（per-round 小计），同步经 ChatModelListener。
     * 单参重载压力/展示两锚同值：只知总量不知拆分的调用方与单测用。
     */
    public void updateRealUsage(long total) {
        updateRealUsage(total, total);
    }

    /**
     * 注入真实用量锚点（拆分口径，2026-12-19 ContextRing 超 100% 修复）：
     * pressureTokens = input+output（压缩/降级触发保守一点没错——生成也要占空间）；
     * displayTokens = input-only（展示水位，见 displayContextTokens 注释）。各自 0/负忽略。
     */
    public void updateRealUsage(long pressureTokens, long displayTokens) {
        if (pressureTokens > 0) {
            realContextTokens = pressureTokens;
        }
        if (displayTokens > 0) {
            displayContextTokens = displayTokens;
        }
    }

    /** 双锚一并清零：折叠/降级/清空后旧锚已不描述新上下文，等下一轮真实上报再武装。 */
    private void resetAnchors() {
        realContextTokens = 0;
        displayContextTokens = 0;
    }
    /** 缺 id 工具调用的合成 id 序列（call_mem_N），AtomicInteger 防并发 add 撞号。 */
    private final java.util.concurrent.atomic.AtomicInteger idSeq = new java.util.concurrent.atomic.AtomicInteger();
    /** 当前生效的压缩总时限（默认 {@link #SUMMARY_TIMEOUT_MS}，单测可调）。 */
    volatile long summaryTimeoutMs = SUMMARY_TIMEOUT_MS;
    /**
     * per-model 压缩参数覆盖供给（pi 的 getCompactionSettings(model) 口径）：supplier 每次阈值
     * 解析（5s TTL）时现读——改 app_config 下回合生效，无需重启。null/EMPTY = 无覆盖。
     */
    public void setCompactionOverridesSupplier(java.util.function.Supplier<CompactionOverrides> supplier) {
        this.overridesSupplier = supplier;
        // 立即失效缓存：正在进行的会话不等 5s TTL
        this.thresholdResolvedAt = 0;
    }

    /** 当前生效覆盖（refreshWindowCache 时刷新；无 supplier 时恒 EMPTY）。 */
    private volatile CompactionOverrides activeOverrides = CompactionOverrides.EMPTY;
    private volatile java.util.function.Supplier<CompactionOverrides> overridesSupplier;

    /** 保留区 token 预算：覆盖值优先，未覆盖用常量 {@link #KEEP_RECENT_TOKENS}。 */
    private int effectiveKeepRecentTokens() {
        Integer o = activeOverrides.keepRecentTokens();
        return o != null && o > 0 ? o : KEEP_RECENT_TOKENS;
    }
    /** 有效阈值/降级线解析缓存（档案解析走 DB 指针）：5 秒 TTL，见 {@link #refreshWindowCache()}。 */
    private static final long THRESHOLD_TTL_MS = 5_000;
    private volatile double cachedThreshold = -1;
    private volatile double cachedCeiling = -1;
    /** 档案窗口 token 原值（0=未配置；与阈值/降级线同源缓存，压缩事件的窗口占比展示用）。 */
    private volatile long cachedWindow = 0;
    private volatile long thresholdResolvedAt = 0;
    private volatile dev.langchain4j.store.memory.chat.ChatMemoryStore store;

    /**
     * 摘要模型引用：档案 + 模型构建函数（压缩执行时才解析，档案热更即生效）。
     * streamingModelBuilder 为 null 或档案关闭流式时摘要走同步 {@code modelBuilder} 兜底。
     */
    public record ModelProfileRef(top.dddpeter.himate.model.ModelProfile profile,
                                  java.util.function.Function<top.dddpeter.himate.model.ModelProfile,
                                          dev.langchain4j.model.chat.ChatModel> modelBuilder,
                                  java.util.function.Function<top.dddpeter.himate.model.ModelProfile,
                                          dev.langchain4j.model.chat.StreamingChatModel> streamingModelBuilder) {
        /** 兼容构造：不带流式构建器（同步摘要兜底）。 */
        public ModelProfileRef(top.dddpeter.himate.model.ModelProfile profile,
                               java.util.function.Function<top.dddpeter.himate.model.ModelProfile,
                                       dev.langchain4j.model.chat.ChatModel> modelBuilder) {
            this(profile, modelBuilder, null);
        }
    }

    public AutoCompactingChatMemory(Object memoryId,
                                    UnaryOperator<ModelProfileRef> profileSupplier,
                                    double compactThresholdTokens,
                                    MemoryCheckpointStore checkpointStore,
                                    CompactionListener listener) {
        this.memoryId = memoryId;
        this.profileSupplier = profileSupplier;
        this.compactThresholdTokens = compactThresholdTokens;
        this.checkpointStore = checkpointStore;
        this.listener = listener;
    }

    /** 绑定持久化 store 并恢复历史（构建后调用一次）；恢复时顺带修复存量畸形序列与超大工具结果。 */
    public void bindStore(dev.langchain4j.store.memory.chat.ChatMemoryStore store) {
        this.store = store;
        messages.set(new ArrayList<>(store.getMessages(memoryId)));
        sanitize();
        capOversizedResultOnBind();
    }

    /**
     * 恢复存量时扫一遍：单条工具结果估算 token ≥ 窗口 25% OR 纯长度 ≥ 100K chars →
     * 整条 tombstone 占位 + 原文归档（与 {@link #add} 当刻即时占位同机制）。
     * 旧会话存量大图 data URL 若原样进 provider 请求必爆窗口。
     *
     * <p>委托 {@link #evictOversizedToolResults()}：恢复（bind）与 provider 400 兜底
     * （{@link #markContextOverflow}）共用同一套占位逻辑，幂等可反复调用。
     */
    private void capOversizedResultOnBind() {
        evictOversizedToolResults();
    }

    /**
     * 占位窗口内所有超预算的工具结果（幂等，可反复调用）：单条估算 ≥ 窗口 25% OR 纯长度 ≥
     * 100K chars → 整条 tombstone + 原文归档。已占位的跳过（{@link #isDegraded}）。
     *
     * <p>不止 {@code bindStore} 恢复时用：provider 报 400 后由 {@link #markContextOverflow}
     * 也调它——超大纯文本工具结果（如多轮累积的 recallHistory 输出）钉在保留区跨轮原样重放，
     * 是「400 → 强制折叠 → 保留区原样重放 → 再 400」死循环的元凶（图片 part 由
     * {@link #evictImageParts()} 单独兜底，此处管文本）。窗口取档案值、无档案用
     * {@link #FALLBACK_CONTEXT_WINDOW}，不信过时的 {@code realContextTokens} 锚点。
     *
     * @return 实际占位的工具结果条数（0 = 窗口内无超标结果）
     */
    public int evictOversizedToolResults() {
        List<ChatMessage> cur = messages.get();
        if (cur.isEmpty()) {
            return 0;
        }
        refreshWindowCache();
        int windowTokens = (int) Math.min(cachedWindow > 0 ? cachedWindow : FALLBACK_CONTEXT_WINDOW,
                Integer.MAX_VALUE);
        int perResultBudget = Math.max(4_000, windowTokens / 4);
        List<ChatMessage> next = null;
        int healed = 0;
        for (int i = 0; i < cur.size(); i++) {
            if (!(cur.get(i) instanceof ToolExecutionResultMessage tr)
                    || tr.text() == null || isDegraded(tr)) {
                continue;
            }
            int len = tr.text().length();
            int estTokens = ChatMessageText.tokensOf(tr.text());
            if (estTokens < perResultBudget && len < 100_000) {
                continue;
            }
            if (next == null) {
                next = new ArrayList<>(cur);
            }
            int seq = 0;
            try {
                seq = archive(List.<ChatMessage>of(tr), MemoryCheckpointStore.KIND_DEGRADE, null);
            } catch (Exception e) {
                log.error("超大工具结果归档失败，仍保留原文: id={} len={} error={}",
                        memoryId, len, e.getMessage());
            }
            next.set(i, replaceToolResultText(tr, instantPlaceholder(tr, seq, estTokens, len)));
            healed++;
        }
        if (next != null) {
            // 调用方仅 bindStore（启动恢复，无并发）与 markContextOverflow（400 onError，
            // session 互斥锁保证该 session 无并发 add）——直接 set 即可，无需 CAS。
            messages.set(next);
            persist();
            resetAnchors(); // 锚点已不描述占位后的上下文：清零等下一轮真实上报
            log.warn("占位窗口内超大工具结果: id={} {} 条（单条预算 {} token）",
                    memoryId, healed, perResultBudget);
        }
        return healed;
    }

    @Override
    public Object id() {
        return memoryId;
    }

    @Override
    public void add(ChatMessage message) {
        List<ChatMessage> next;
        List<ChatMessage> cur;
        List<ChatMessage> trimmedAway = null;
        // 占位降级：每次 add 只规划与归档一次，CAS 失败重试时按消息身份复用（重复归档会让
        // 检查点出现同批原文的两份）；先归档后置换——宁可不降级，也不能丢原文
        List<ToolExecutionResultMessage> degradePicked = null;
        java.util.IdentityHashMap<ChatMessage, String> degradePlaceholders = null;
        int degradeSeq = 0;
        // 紧急降级（当前回合自身撑爆窗口）：除最新一条工具结果外全部占位；同样只规划归档一次
        List<ToolExecutionResultMessage> emergencyPicked = null;
        java.util.IdentityHashMap<ChatMessage, String> emergencyPlaceholders = null;
        int emergencySeq = 0;
        // 单条超大工具结果即时占位：不依赖过时的 realContextTokens 锚点——大图 tool result 进窗
        // 当下，上一轮锚点还没覆盖这轮体量，降级条件永远不触发（2026-12-12 图片爆窗 164 万 token）
        String instantPlaceholder = null;
        int instantSeq = 0;
        // CAS 重试：与压缩写回共用 AtomicReference，避免谁后 set 谁覆盖另一端的结果
        do {
            cur = messages.get();
            // 缺 id 的工具调用/结果就地归一化：源头消除脏数据，压缩配对（按 id）才能正常工作
            ChatMessage normalized = normalizeToolIds(message, cur);
            // 即时占位：单条工具结果估算 ≥ 窗口 25% OR 纯长度 ≥ 100K chars → 整条 tombstone + 归档
            if (instantPlaceholder == null && normalized instanceof ToolExecutionResultMessage tr
                    && tr.text() != null) {
                refreshWindowCache();
                int windowTokens = (int) Math.min(
                        cachedWindow > 0 ? cachedWindow : estimateTokens(cur), Integer.MAX_VALUE);
                int perResultBudget = Math.max(4_000, windowTokens / 4);
                int len = tr.text().length();
                int estTokens = ChatMessageText.tokensOf(tr.text());
                if (estTokens >= perResultBudget || len >= 100_000) {
                    try {
                        instantSeq = archive(List.<ChatMessage>of(tr), MemoryCheckpointStore.KIND_DEGRADE, null);
                    } catch (Exception e) {
                        log.error("单条超大工具结果归档失败，仍保留原文（可能进窗即爆 provider）: id={} len={} error={}",
                                memoryId, len, e.getMessage());
                    }
                    instantPlaceholder = instantPlaceholder(tr, instantSeq, estTokens, len);
                }
            }
            if (instantPlaceholder != null && normalized instanceof ToolExecutionResultMessage tr) {
                normalized = replaceToolResultText(tr, instantPlaceholder);
            }
            if (normalized instanceof SystemMessage) {
                // 框架语义：system 唯一且在首位，重复 add 视为替换
                next = new ArrayList<>(cur.size() + 1);
                next.add(normalized);
                for (ChatMessage m : cur) {
                    if (!(m instanceof SystemMessage)) {
                        next.add(m);
                    }
                }
            } else {
                next = new ArrayList<>(cur);
                next.add(normalized);
                // 本轮模型已出结论（AiMessage 进窗）：前轮直注的图片 base64 使命完成，
                // 就地回收为路径标签（text part 里并存了 [image:path]），base64 不再跨轮重放。
                // 识别失败无 AiMessage，走 markContextOverflow → evictImageParts 兜底。
                // 只认终答：带工具调用请求的 AiMessage 是中间轮（框架在工具执行前就 add），
                // 此时回收会让同一回合的第 2 轮起就看不到图——模型调一次工具图片即失效
                if (normalized instanceof AiMessage ai && !ai.hasToolExecutionRequests()) {
                    next.replaceAll(m -> hasImagePart(m) ? stripImageParts((UserMessage) m) : m);
                }
            }
            trimmedAway = null;
            if (realContextTokens > 0 && realContextTokens >= degradeCeilingTokens()) {
                if (degradePicked == null && degradePlaceholders == null) {
                    DegradePlan plan = planDegrade(next);
                    if (plan == null) {
                        degradePicked = List.of();
                        degradePlaceholders = new java.util.IdentityHashMap<>();
                    } else {
                        try {
                            // 泛型不变：List<ToolExecutionResultMessage> 需显式拓宽为 List<ChatMessage>
                            degradeSeq = archive(new ArrayList<>(plan.picked()),
                    MemoryCheckpointStore.KIND_DEGRADE, null);
                            degradePicked = plan.picked();
                            degradePlaceholders = placeholdersOf(plan.picked(), degradeSeq);
                        } catch (Exception e) {
                            log.error("占位降级归档失败，本次放弃降级（原文保留）: id={} count={} error={}",
                                    memoryId, plan.picked().size(), e.getMessage());
                            degradePicked = List.of();
                            degradePlaceholders = new java.util.IdentityHashMap<>();
                        }
                    }
                }
                if (!degradePlaceholders.isEmpty()) {
                    next = applyDegrade(next, degradePlaceholders);
                }
                // 二次兜底：旧回合没有可降级的候选（或归档失败放弃降级），说明是当前回合自身撑爆窗口
                // （典型：一个回合里 loadImage 多张大图）。此时「当前回合不动」的约束必须让路，
                // 除最新一条工具结果外全部占位——消息槽保留、配对不破，原文可 recallHistory 找回。
                if (degradePlaceholders.isEmpty() && emergencyPicked == null && emergencyPlaceholders == null) {
                    DegradePlan plan = planEmergencyDegrade(next);
                    List<ToolExecutionResultMessage> picked = plan == null ? List.of() : plan.picked();
                    if (picked.isEmpty()) {
                        emergencyPicked = List.of();
                        emergencyPlaceholders = new java.util.IdentityHashMap<>();
                    } else {
                        try {
                            emergencySeq = archive(new ArrayList<>(picked),
                                    MemoryCheckpointStore.KIND_DEGRADE, null);
                            emergencyPicked = picked;
                            emergencyPlaceholders = placeholdersOf(picked, emergencySeq);
                        } catch (Exception e) {
                            log.error("紧急占位降级归档失败，本次放弃降级（原文保留）: id={} count={} error={}",
                                    memoryId, picked.size(), e.getMessage());
                            emergencyPicked = List.of();
                            emergencyPlaceholders = new java.util.IdentityHashMap<>();
                        }
                    }
                }
                if (emergencyPlaceholders != null && !emergencyPlaceholders.isEmpty()) {
                    next = applyDegrade(next, emergencyPlaceholders);
                }
            }
            if (next.size() > HARD_MAX_MESSAGES) {
                HardTrimResult ht = hardTrim(next);
                next = ht.remaining();
                trimmedAway = ht.dropped();
            }
        } while (!messages.compareAndSet(cur, next));
        if (instantSeq > 0) {
            resetAnchors();
            log.warn("单条工具结果过大即时占位: id={} 已完整归档为检查点 #{}（整条 tombstone，原文可 recallHistory）",
                    memoryId, instantSeq);
        }
        if (degradeSeq > 0) {
            // 锚点已不描述降级后的上下文：清零等下一轮真实上报再武装（防同一旧锚反复触发）
            resetAnchors();
            log.info("占位降级完成: id={} {} 条工具输出已归档为检查点 #{}（展示水位 {} → {}）",
                    memoryId, degradePicked.size(), degradeSeq, estimateTokens(cur), estimateTokens(next));
            refreshWindowCache();
            notify(new CompactionEvent("degraded", cur.size(), estimateTokens(cur),
                    next.size(), estimateTokens(next), degradeSeq, 0, cachedWindow, 0, null));
        }
        if (emergencySeq > 0) {
            resetAnchors();
            log.warn("当前回合工具输出超出窗口预算，紧急占位降级: id={} {} 条已归档为检查点 #{}（展示水位 {} → {}）",
                    memoryId, emergencyPicked.size(), emergencySeq, estimateTokens(cur), estimateTokens(next));
        }
        // 归档在 CAS 成功后执行：并发 add 各自重算裁剪时，只有写入成功的这份归档（重复归档
        // 会让检查点出现同批原文的两份，recallHistory 检索出重复段落）
        if (trimmedAway != null && !trimmedAway.isEmpty()) {
            // 占位消息的原文已作为 DEGRADE 检查点归档过，不再重复归档占位文本
            List<ChatMessage> toArchive = new ArrayList<>(trimmedAway.size());
            for (ChatMessage m : trimmedAway) {
                if (!(m instanceof ToolExecutionResultMessage tr && isDegraded(tr))) {
                    toArchive.add(m);
                }
            }
            if (!toArchive.isEmpty()) {
                try {
                    archive(toArchive, MemoryCheckpointStore.KIND_HARD_TRIM, null);
                } catch (Exception e) {
                    log.error("硬裁剪归档失败，以下消息将丢失: id={} count={} error={}",
                            memoryId, toArchive.size(), e.getMessage());
                }
            }
        }
        persist();
        compactIfNeeded();
    }

    /**
     * 就地归一化缺失的 tool_call / tool 结果 id（流式上游偶发不带 id，回传严格网关会被
     * 「messages 参数非法」类错误拒绝）：AiMessage 的请求补合成 id；结果消息认领尾部最近
     * 一组未消费的请求 id。认领不到时保持 null，由出站净化器按孤儿结果处理。
     */
    private ChatMessage normalizeToolIds(ChatMessage message, List<ChatMessage> current) {
        if (message instanceof AiMessage ai && ai.hasToolExecutionRequests()) {
            boolean hasBlank = ai.toolExecutionRequests().stream().anyMatch(r -> isBlank(r.id()));
            if (!hasBlank) {
                return ai;
            }
            List<dev.langchain4j.agent.tool.ToolExecutionRequest> rebuilt = new ArrayList<>(ai.toolExecutionRequests());
            for (int i = 0; i < rebuilt.size(); i++) {
                dev.langchain4j.agent.tool.ToolExecutionRequest r = rebuilt.get(i);
                if (isBlank(r.id())) {
                    rebuilt.set(i, r.toBuilder().id("call_mem_" + idSeq.incrementAndGet()).build());
                }
            }
            return ai.toBuilder().toolExecutionRequests(rebuilt).build();
        }
        if (message instanceof ToolExecutionResultMessage tr && isBlank(tr.id())) {
            String claim = claimUnfulfilledRequestId(current);
            if (claim != null) {
                return tr.toBuilder().id(claim).build();
            }
        }
        return message;
    }

    /** 从尾部向前找最近一组 AiMessage tool_calls，返回其中第一个还没有结果认领的请求 id。 */
    private static String claimUnfulfilledRequestId(List<ChatMessage> list) {
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i) instanceof AiMessage ai && ai.hasToolExecutionRequests()) {
                List<String> unfulfilled = new ArrayList<>();
                for (dev.langchain4j.agent.tool.ToolExecutionRequest r : ai.toolExecutionRequests()) {
                    if (!isBlank(r.id())) {
                        unfulfilled.add(r.id());
                    }
                }
                for (int j = i + 1; j < list.size(); j++) {
                    if (list.get(j) instanceof ToolExecutionResultMessage res && !isBlank(res.id())) {
                        unfulfilled.remove(res.id());
                    }
                }
                return unfulfilled.isEmpty() ? null : unfulfilled.get(0);
            }
        }
        return null;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /**
     * 修复存储中已存在的畸形消息序列（工具链中途失败残留、缺 id 等），见
     * {@link MessageSanitizer}。在会话恢复与 LLM 调用失败后调用；没有畸形时零成本返回。
     *
     * @return 是否发生了修复写回
     */
    public boolean sanitize() {
        List<ChatMessage> cur;
        List<ChatMessage> next;
        do {
            cur = messages.get();
            // synthesizeUser=false：记忆持久化不合成「继续。」幽灵 user（会固化进窗口诱导擅自续跑），
            // 出站序列缺 user 由 SelfHealing 模型侧 sanitize 兜底
            MessageSanitizer.Result result = MessageSanitizer.sanitize(cur, false);
            if (!result.changed()) {
                return false;
            }
            next = new ArrayList<>(result.messages());
        } while (!messages.compareAndSet(cur, next));
        persist();
        log.info("会话记忆已修复畸形消息序列: id={} {} 条", memoryId, next.size());
        return true;
    }

    /**
     * 追加用户消息，末尾已是 UserMessage 时合并进同一条（方案 A，PLAN-INTERJECT-MEMORY-PERSIST）。
     * 插话写入记忆走此入口：transformer 在框架 replaceLast 之后应用，首回合记忆末尾就是
     * 用户原始消息，直接 add 会造成 user→user 连续两条——Anthropic 适配器不合并（1.18.0
     * 实测原样透传），API 会 400。合并保留原文在前、插话在后，模型读到的顺序与对话时序一致。
     * CAS 写入与 {@link #add} 共用 AtomicReference，压缩写回不会互相覆盖。
     *
     * @return true=发生了合并（末尾被替换），false=普通追加
     */
    public boolean appendOrMergeUserMessage(ChatMessage message) {
        List<ChatMessage> cur;
        List<ChatMessage> next;
        boolean merged;
        do {
            cur = messages.get();
            merged = !cur.isEmpty()
                    && cur.get(cur.size() - 1) instanceof dev.langchain4j.data.message.UserMessage
                    && message instanceof dev.langchain4j.data.message.UserMessage;
            if (merged) {
                var lastU = (dev.langchain4j.data.message.UserMessage) cur.get(cur.size() - 1);
                var inU = (dev.langchain4j.data.message.UserMessage) message;
                next = new ArrayList<>(cur);
                next.set(next.size() - 1, dev.langchain4j.data.message.UserMessage.from(
                        lastU.singleText() + "\n\n" + inU.singleText()));
            } else {
                next = new ArrayList<>(cur);
                next.add(message);
            }
        } while (!messages.compareAndSet(cur, next));
        persist();
        compactIfNeeded();
        return merged;
    }

    @Override
    public List<ChatMessage> messages() {
        // 活跃打点（2026-12-24）：每次读记忆都是“这一跳要发 LLM 请求”，比请求入口的
        // memoryLastAccess 细得多——长任务/工具循环期间入口早已走过，只有这里持续发生。
        lastReadAt = System.currentTimeMillis();
        return applyToolArgRewrites(messages.get());
    }

    /**
     * 记忆最后一次被读取的时刻（毫秒）。TTL 清理据此判断会话是否仍在使用中，
     * 见 {@code AssistantRegistry.cleanupExpiredMemory}。
     */
    private volatile long lastReadAt = 0L;

    /** 只读访问器：0 表示本实例尚未被读过。 */
    public long lastReadAt() {
        return lastReadAt;
    }

    /** 工具入参改写查询（PLAN-HOOKS-REWRITE）：toolUseId → 生效参数 JSON；未命中返回 null。 */
    @FunctionalInterface
    public interface ToolArgRewriter {
        String effectiveArgs(String toolUseId);
    }

    private volatile ToolArgRewriter toolArgRewriter;

    /** 挂改写登记表查询（AssistantRegistry 构建记忆时挂；null 即不替换）。 */
    public void setToolArgRewriter(ToolArgRewriter rewriter) {
        this.toolArgRewriter = rewriter;
    }

    /**
     * 读取时替换：hook 改写生效的工具调用，模型历史里 tool_use 的 arguments 换成生效参数
     * （三读者一致性：与实际执行、SSE 工具卡、turnStore 同参）。落盘仍是原参，读取时按
     * 登记表替换——登记表 TTL 1h，过期后历史回落原参（可接受：改写收益集中在当前回合）。
     */
    private List<ChatMessage> applyToolArgRewrites(List<ChatMessage> list) {
        ToolArgRewriter rewriter = toolArgRewriter;
        if (rewriter == null || list == null || list.isEmpty()) {
            return list;
        }
        boolean changed = false;
        List<ChatMessage> out = new ArrayList<>(list.size());
        for (ChatMessage m : list) {
            if (m instanceof AiMessage am && am.hasToolExecutionRequests()) {
                List<dev.langchain4j.agent.tool.ToolExecutionRequest> reqs = am.toolExecutionRequests();
                List<dev.langchain4j.agent.tool.ToolExecutionRequest> rebuilt = null;
                for (int i = 0; i < reqs.size(); i++) {
                    dev.langchain4j.agent.tool.ToolExecutionRequest r = reqs.get(i);
                    String effective = r.id() == null ? null : rewriter.effectiveArgs(r.id());
                    if (effective != null && !effective.equals(r.arguments())) {
                        if (rebuilt == null) {
                            rebuilt = new ArrayList<>(reqs);
                        }
                        rebuilt.set(i, dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                                .id(r.id()).name(r.name()).arguments(effective).build());
                    }
                }
                if (rebuilt != null) {
                    out.add(am.toBuilder().toolExecutionRequests(rebuilt).build());
                    changed = true;
                    continue;
                }
            }
            out.add(m);
        }
        return changed ? out : list;
    }

    /**
     * 当前窗口展示水位（token）：展示锚（input-only，模型返回，唯一可信）优先——
     * 压力锚含 output 会高估水位；展示锚未知时回退压力锚，再回退 legacy 字符估算兜底展示。
     * 仅展示用途，禁止参与任何决策。
     */
    public int estimatedTokens() {
        if (displayContextTokens > 0) {
            return (int) Math.min(displayContextTokens, Integer.MAX_VALUE);
        }
        if (realContextTokens > 0) {
            return (int) Math.min(realContextTokens, Integer.MAX_VALUE);
        }
        return estimateTokens(messages.get());
    }

    /**
     * provider 明确报上下文超限：给下一次 add 置强制压缩信号。本地水位一概不信
     * （token ≠ 字符，估算无法对齐网关实际计价），只有 provider 的 400 才暴露真实水位。
     * 强制折叠绕过退避与成功冷却，避免同一窗口被反复拒绝；成功后信号自动清除。
     *
     * <p>同时回收两类"钉在保留区、跨轮原样重放"的超窗元凶（400 已证明当前窗口装不下，留着只会
     * 让下一轮继续被拒）：
     * <ul>
     *   <li>图片 base64（{@link #evictImageParts()}）：直注的 image part 钉在 UserMessage 永久
     *       重放；回收后 path 标签仍在文本里，模型后续可用 loadImage 重新查看。</li>
     *   <li>超大纯文本工具结果（{@link #evictOversizedToolResults()}）：多轮累积的巨型 tool result
     *       （如递归自嵌套的 recallHistory 输出）同样钉在保留区原样重放，是 400 → 强制折叠 → 再 400
     *       死循环的元凶（2026-12-12 实证：单条 37.9MB 会话消息 = 34 轮 recallHistory 递归，
     *       切到大窗口模型后撞 262K 报 700K）。占位为 tombstone，原文可 recallHistory 找回。</li>
     * </ul>
     */
    public void markContextOverflow() {
        contextOverflowSeen = true;
        evictImageParts();
        evictOversizedToolResults();
    }

    /**
     * 回收图片 base64：把含 ImageContent 的 UserMessage 重建为纯文本（丢 image part、保留
     * TextContent——直注路线在 text 里并存了 [image:path] 标签，模型凭 path 调 loadImage
     * 可重新查看）。base64 从此不再跨轮重放；图片文件在本地磁盘随时可重读，无需归档检查点。
     * 幂等：重建后的消息不含 ImageContent，重复扫描无副作用。
     *
     * @return 实际回收的图片 part 数（0 = 窗口内无图，无事可做）
     */
    public int evictImageParts() {
        while (true) {
            List<ChatMessage> cur = messages.get();
            int count = 0;
            List<ChatMessage> rebuilt = null;
            for (ChatMessage m : cur) {
                if (hasImagePart(m)) {
                    if (rebuilt == null) {
                        rebuilt = new ArrayList<>(cur.size());
                    }
                    rebuilt.add(stripImageParts((UserMessage) m));
                    count++;
                } else if (rebuilt != null) {
                    rebuilt.add(m);
                }
            }
            if (count == 0) {
                return 0;
            }
            if (messages.compareAndSet(cur, rebuilt)) {
                resetAnchors(); // 锚点已不描述回收后的上下文：清零等下一轮真实上报
                persist();
                log.info("图片 base64 已回收: id={} {} 条 UserMessage 重建为路径标签（base64 不再跨轮重放）",
                        memoryId, count);
                return count;
            }
            // CAS 失败说明并发 add 改了列表，重扫（幂等：已重建的消息无 ImageContent，返回 0）
        }
    }

    /** 该消息是否为含 ImageContent 的 UserMessage（不依赖 langchain4j 版本差异的 containsImage API）。 */
    private static boolean hasImagePart(ChatMessage m) {
        if (!(m instanceof UserMessage um)) {
            return false;
        }
        for (dev.langchain4j.data.message.Content c : um.contents()) {
            if (c instanceof dev.langchain4j.data.message.ImageContent) {
                return true;
            }
        }
        return false;
    }

    private static UserMessage stripImageParts(UserMessage um) {
        java.util.List<dev.langchain4j.data.message.Content> kept = new ArrayList<>();
        for (dev.langchain4j.data.message.Content c : um.contents()) {
            if (!(c instanceof dev.langchain4j.data.message.ImageContent)) {
                kept.add(c);
            }
        }
        if (kept.isEmpty()) {
            kept.add(dev.langchain4j.data.message.TextContent.from(
                    "【图片已回收，图片文件仍在磁盘，可用 loadImage 工具按路径重新查看】"));
        }
        return UserMessage.builder().contents(kept).build();
    }

    @Override
    public void clear() {
        messages.set(new ArrayList<>());
        contextOverflowSeen = false;
        resetAnchors();
        persist();
    }

    /** 硬裁窗结果：裁后保留列表 + 被裁掉待归档的消息。 */
    private record HardTrimResult(List<ChatMessage> remaining, List<ChatMessage> dropped) {}

    /**
     * 硬裁兜底（占位降级后仍超条数）：保 system + UserMessage + 最新若干条其余消息。
     * UserMessage 是窗口里语义密度最高、体量最小的消息（任务意图/纠偏指令），裁掉它们等于
     * 撕掉任务目标——事故实证：第一刀裁掉的正是 13 token 的原始意图，目标从此蒸发。
     * 用户消息自身超限（病态窗口）时只保护最新的一部分，最旧的照裁但照归档，不静默丢。
     * 边界避开孤儿 tool result（与压缩边界同一套规则）。
     */
    private HardTrimResult hardTrim(List<ChatMessage> list) {
        boolean hasSystem = list.get(0) instanceof SystemMessage;
        int from = hasSystem ? 1 : 0;
        int users = 0;
        for (int i = from; i < list.size(); i++) {
            if (list.get(i) instanceof UserMessage) {
                users++;
            }
        }
        int protectBudget = Math.max(HARD_MAX_MESSAGES - 1 - KEEP_RECENT, 0);
        int protectedFromOrdinal = Math.max(users - protectBudget, 0);   // 序号 ≥ 此值的 UserMessage 受保护
        int tailBudget = Math.max(HARD_MAX_MESSAGES - 1 - Math.min(users, protectBudget), KEEP_RECENT);
        // 硬裁是条数兜底防线，用纯条数版本（不走 token 预算——此时窗口已爆炸，保留尾部条数即可）
        int start = countBudgetStart(list, from, tailBudget);
        while (start > from && hasOrphanResultBefore(list, start)) {
            start--;
        }
        List<ChatMessage> kept = new ArrayList<>();
        if (hasSystem) {
            kept.add(list.get(0));
        }
        List<ChatMessage> dropped = new ArrayList<>();
        int ordinal = 0;
        for (int i = from; i < start; i++) {
            ChatMessage m = list.get(i);
            if (m instanceof UserMessage) {
                if (ordinal++ >= protectedFromOrdinal) {
                    kept.add(m);
                    continue;
                }
            }
            dropped.add(m);
        }
        kept.addAll(list.subList(start, list.size()));
        return new HardTrimResult(kept, dropped);
    }

    // ==================== 占位降级（PLAN-CONTEXT-ANCHOR L1） ====================

    /** 降级规划结果：待降级的工具结果（按体量字符数降序全部选入）。 */
    private record DegradePlan(List<ToolExecutionResultMessage> picked) {}

    /**
     * 规划占位降级：当前回合之前的工具结果按体量（字符数）降序整批降级，全部选入——本地不估算
     * 「降到目标还需几条」（token ≠ 字符，模拟扣除必然失准）。消息槽保留（AiMessage↔结果的配对
     * 关系原样不动），只换正文本体；UserMessage、摘要消息、AiMessage（工具调用请求）、当前回合
     * （最后一条 UserMessage 起）的全部工具结果一律不动。
     *
     * <p>当前回合全保留的约束不可破——最近一条 UserMessage 之后的全部内容是模型正在消化的，
     * 降级任何一条都会让模型拿着占位提示去做推理，上下文丢失。这是 Pi 等实现的一致做法。
     */
    private DegradePlan planDegrade(List<ChatMessage> list) {
        int from = !list.isEmpty() && list.get(0) instanceof SystemMessage ? 1 : 0;
        int lastUser = lastUserMessageIndex(list);
        int end = lastUser < 0 ? list.size() : lastUser;   // 当前回合（最后一条 UserMessage 起）不动
        List<ToolExecutionResultMessage> candidates = new ArrayList<>();
        for (int i = from; i < end; i++) {
            collectDegradeCandidate(list, i, candidates, true);
        }
        return pickAllBySize(candidates);
    }

    /**
     * 紧急降级规划（当前回合自身撑爆窗口时）：除最新一条工具结果外，窗口内所有未降级的工具结果
     * 都降级。planDegrade 的「当前回合不动」约束在此时会让窗口无路可退——一个回合里连读多张大图
     * 或超大工具输出，旧回合又没有候选，不降当前回合就必然带着超限上下文去撞 provider。
     * 最新一条必须保留：它是模型本轮正要消化的结果，降掉等于让本轮白跑。水位是否回落不本地
     * 验证（无锚估算），交给下一轮真实上报。
     */
    private DegradePlan planEmergencyDegrade(List<ChatMessage> list) {
        int lastUser = lastUserMessageIndex(list);
        if (lastUser < 0) {
            return null;   // 没有回合边界就不做紧急降级（老 readFile 结果交给摘要压缩/硬裁）
        }
        int lastResult = -1;
        for (int i = list.size() - 1; i > lastUser; i--) {
            if (list.get(i) instanceof ToolExecutionResultMessage) {
                lastResult = i;
                break;
            }
        }
        List<ToolExecutionResultMessage> candidates = new ArrayList<>();
        ToolExecutionResultMessage newest = null;
        for (int i = lastUser + 1; i < list.size(); i++) {
            if (i == lastResult) {
                if (list.get(i) instanceof ToolExecutionResultMessage tr && !isDegraded(tr)) {
                    newest = tr;
                }
                continue;
            }
            // 当前回合不受「刚读过 readFile 不降级」保护——保护只会让本轮窗口无路可退
            collectDegradeCandidate(list, i, candidates, false);
        }
        if (candidates.isEmpty()) {
            return newest == null ? null : new DegradePlan(List.of(newest));
        }
        return pickAllBySize(candidates);
    }

    /**
     * 候选按体量（字符数，纯数据排序，非 token 换算）降序全部选入。宁多勿少：占位文本即
     * tombstone（原文可 recallHistory 找回），半截超限窗口去撞 provider 的代价更高。
     */
    private static DegradePlan pickAllBySize(List<ToolExecutionResultMessage> candidates) {
        if (candidates.isEmpty()) {
            return null;
        }
        candidates.sort(java.util.Comparator.comparingInt(ChatMessageText::textLength).reversed());
        return new DegradePlan(new ArrayList<>(candidates));
    }

    /** 单条消息候选收集：工具结果（未降级）+ 非已读 readFile。 */
    private void collectDegradeCandidate(List<ChatMessage> list, int i,
                                          List<ToolExecutionResultMessage> candidates,
                                          boolean protectRecentRead) {
        ChatMessage m = list.get(i);
        if (m instanceof ToolExecutionResultMessage tr && !isDegraded(tr)) {
            // 已读保护（「readFile 效率太低」治理）：窗口内刚读过的 readFile 结果不降级——
            // 降级占位会逼模型重读整文件，烧轮预算远超省下的 token。按会话粒度判定。
            if (protectRecentRead && "readFile".equals(tr.toolName()) && recentlyRead()) {
                return;
            }
            candidates.add(tr);
        }
    }

    private static java.util.IdentityHashMap<ChatMessage, String> placeholdersOf(
            List<ToolExecutionResultMessage> picked, int checkpointSeq) {
        java.util.IdentityHashMap<ChatMessage, String> map = new java.util.IdentityHashMap<>();
        for (ToolExecutionResultMessage tr : picked) {
            map.put(tr, degradePlaceholderText(tr, checkpointSeq));
        }
        return map;
    }

    /** 占位文本本身即 tombstone：模型据此知道有内容被归档、知道用 recallHistory 找回。 */
    private static String degradePlaceholderText(ToolExecutionResultMessage tr, int checkpointSeq) {
        String seqNote = checkpointSeq > 0 ? "（检查点 #" + checkpointSeq + "）" : "";
        return DEGRADE_MARK + tr.toolName() + " 的输出约 " + ChatMessageText.textLength(tr)
                + " 字符已移出上下文窗口" + seqNote + "，需要原文时调用 recallHistory 工具检索。";
    }

    /** 按消息身份应用占位替换（ToolExecutionResultMessage 的 equals 是值语义，必须用 IdentityHashMap）。 */
    private static List<ChatMessage> applyDegrade(List<ChatMessage> list,
                                                  java.util.IdentityHashMap<ChatMessage, String> placeholders) {
        List<ChatMessage> out = new ArrayList<>(list.size());
        for (ChatMessage m : list) {
            String ph = placeholders.get(m);
            if (ph == null) {
                out.add(m);
            } else {
                out.add(replaceToolResultText((ToolExecutionResultMessage) m, ph));
            }
        }
        return out;
    }

    /** 即时占位文案：整条 tombstone + 归档原文（非半截截断），模型能识别并按需调 recallHistory。 */
    private static String instantPlaceholder(ToolExecutionResultMessage tr, int checkpointSeq,
                                              int estTokens, int len) {
        StringBuilder sb = new StringBuilder("…【").append(tr.toolName())
                .append(" 输出过大：≈").append(estTokens).append(" token / ").append(len)
                .append(" 字符；完整原文");
        if (checkpointSeq > 0) {
            sb.append("已归档为检查点 #").append(checkpointSeq)
                    .append("，需要完整内容时调用 recallHistory 检索关键词");
        } else {
            sb.append("因归档失败未保存（请重新执行该工具）");
        }
        sb.append("】");
        return sb.toString();
    }

    /** 以新正文重建工具结果（占位降级与超预算截断共用）。 */
    private static ToolExecutionResultMessage replaceToolResultText(ToolExecutionResultMessage tr, String text) {
        // 不能 toBuilder().text(...)：text 与 contents 并存会被 build() 拒绝，从零构建
        var b = ToolExecutionResultMessage.builder().id(tr.id()).toolName(tr.toolName()).text(text);
        if (Boolean.TRUE.equals(tr.isError())) {
            b.isError(true);
        }
        if (tr.attributes() != null && !tr.attributes().isEmpty()) {
            b.attributes(tr.attributes());
        }
        return b.build();
    }

    static boolean isDegraded(ToolExecutionResultMessage tr) {
        return tr.text() != null && tr.text().startsWith(DEGRADE_MARK);
    }

    private void persist() {
        dev.langchain4j.store.memory.chat.ChatMemoryStore s = store;
        if (s != null) {
            s.updateMessages(memoryId, messages.get());
        }
    }

    /** 摘要区最小字符下限：低于此值不值得一次 LLM 摘要调用（当前回合强制保留后的防抖）。 */
    static final int MIN_SUMMARY_REGION_CHARS = 2_000;

    /**
     * 有效压缩阈值（token）：档案配了 contextWindow 时按窗口 × {@link #COMPACT_CONTEXT_RATIO} 动态取，
     * 否则回退构造时的兜底值。每次压缩触发时解析当前档案——用户切换模型立即生效。
     */
    private double effectiveThresholdTokens() {
        refreshWindowCache();
        return cachedThreshold;
    }

    /**
     * 占位降级触发线（token）：窗口 × {@link #DEGRADE_CEILING_RATIO}。档案未配窗口时返回
     * {@link Double#POSITIVE_INFINITY}（不做 token 降级，条数硬裁兜底，维持无窗口档案的原有行为）。
     */
    private double degradeCeilingTokens() {
        refreshWindowCache();
        return cachedCeiling;
    }

    /** 阈值与降级线同源解析（5 秒 TTL 缓存，别每条 add 都查档案）。 */
    private void refreshWindowCache() {
        long now = System.currentTimeMillis();
        if (cachedThreshold >= 0 && now - thresholdResolvedAt < THRESHOLD_TTL_MS) {
            return;
        }
        // per-model 覆盖先取（supplier 现读 app_config，坏 JSON 返回 null 按无覆盖处理）
        CompactionOverrides overrides = CompactionOverrides.EMPTY;
        if (overridesSupplier != null) {
            try {
                CompactionOverrides o = overridesSupplier.get();
                if (o != null && !o.isEmpty()) {
                    overrides = o;
                }
            } catch (Exception e) {
                log.warn("压缩覆盖读取失败，按无覆盖处理: {}", e.getMessage());
            }
        }
        activeOverrides = overrides;
        ModelProfileRef ref = profileSupplier.apply(null);
        Long window = ref == null || ref.profile() == null ? null : ref.profile().getContextWindow();
        if (window == null || window <= 0) {
            // contextWindow 探测失败 → 用兜底窗口 256K 走有窗口路径（比例联动）
            // 如果用户显式传的 compactThresholdTokens 明显偏离默认值（±5000），
            // 尊重它（fixture 压测场景：threshold=1 极频繁压缩 / POSITIVE_INFINITY 不压缩）
            double defaultFallbackThreshold = FALLBACK_CONTEXT_WINDOW * COMPACT_CONTEXT_RATIO;
            boolean userOverride = Math.abs(compactThresholdTokens - 24_000) > 5_000
                    || Double.isInfinite(compactThresholdTokens);
            if (userOverride) {
                cachedThreshold = compactThresholdTokens;
                cachedCeiling = Double.POSITIVE_INFINITY;  // fixture 场景降级保持无穷大
                cachedWindow = 0;
            } else {
                cachedThreshold = FALLBACK_CONTEXT_WINDOW * COMPACT_CONTEXT_RATIO;
                cachedCeiling = FALLBACK_CONTEXT_WINDOW * DEGRADE_CEILING_RATIO;
                cachedWindow = FALLBACK_CONTEXT_WINDOW;
            }
        } else {
            cachedThreshold = window * COMPACT_CONTEXT_RATIO;
            cachedCeiling = window * DEGRADE_CEILING_RATIO;
            cachedWindow = window;
        }
        // per-model 覆盖最后套用：显式配置优先级高于窗口比例推导/兜底值（fixture 的
        // userOverride 场景不含 overrides——supplier 未注入时 overrides 恒 EMPTY）
        if (overrides.compactThresholdTokens() != null && overrides.compactThresholdTokens() > 0) {
            cachedThreshold = overrides.compactThresholdTokens();
        }
        if (overrides.degradeCeilingTokens() != null && overrides.degradeCeilingTokens() > 0) {
            cachedCeiling = overrides.degradeCeilingTokens();
        }
        thresholdResolvedAt = now;
    }

    /**
     * 压缩边界：token 预算优先（Pi 风格 keepRecentTokens=12K），条数兜底（KEEP_RECENT=8）。
     * 仅当档案配了 contextWindow 时启用 token 预算——无窗口场景（测试 fixture 或模型端点
     * 不支持 /models）退回纯条数，避免 token 预算太宽松把全部消息留在保留区。
     *
     * 当前回合起点 = pending 问答链头：从最后一条 UserMessage 向前，把「用户答复的所答对象」
     * ——紧邻的非块 AiMessage 及其间的工具序列——一并纳入保留区。AI 澄清提问与用户答复是
     * 一条逻辑回合：若折叠把提问折进摘要而答复留在原文，模型拿着答复去配旧任务，做的和
     * 用户答的是两回事（上下文粘滞缺陷）。扫描下界是块序列尾（折叠块属于旧内容浓缩，
     * 不属于 pending 链），截断于块边界的畸形序列由孤儿扩展兜住。
     */
    private int keepFromFor(List<ChatMessage> current) {
        refreshWindowCache();
        boolean useTokenBudget = cachedWindow > 0;
        boolean hasSystem = !current.isEmpty() && current.get(0) instanceof SystemMessage;
        int oldFrom = hasSystem ? 1 : 0;
        int blockEnd = lastFoldBlockIndex(current, oldFrom) + 1;
        int keepFrom = recentStart(current, oldFrom, useTokenBudget, effectiveKeepRecentTokens());
        int lastUserIdx = lastUserMessageIndex(current);
        if (lastUserIdx > blockEnd) {
            // 从最后一条 UserMessage（用户答复）向前扩 pending 问答链：工具对逐个扩入；
            // 扩到「纯文本 AiMessage」（AI 澄清提问）即为链头——立即停，防止穿透答复之前的
            // 历史工具回合导致钳制失效（否则 recentStart 会把提问截进摘要，问答对被切开：
            // 模型拿用户答复去配旧任务，做的和答的是两回事）
            int anchor = lastUserIdx;
            while (anchor > blockEnd) {
                ChatMessage prev = current.get(anchor - 1);
                if (!isPendingChainMessage(prev)) {
                    break;
                }
                anchor--;
                if (prev instanceof AiMessage ai && !ai.hasToolExecutionRequests()) {
                    break;
                }
            }
            if (anchor > oldFrom) {
                keepFrom = Math.min(keepFrom, anchor);
                // 防御：畸形序列的工具对被扫描截断时向前扩到闭合（保留区只会变大，无新增孤儿）
                while (keepFrom > blockEnd && hasOrphanResultBefore(current, keepFrom)) {
                    keepFrom--;
                }
            }
        }
        return keepFrom;
    }

    /** pending 问答链成员：非折叠块的 AiMessage（提问/中间输出）与 ToolExecutionResultMessage。 */
    private static boolean isPendingChainMessage(ChatMessage m) {
        if (m instanceof ToolExecutionResultMessage) {
            return true;
        }
        if (m instanceof AiMessage ai) {
            String t = ai.text();
            return t == null || (!t.startsWith(FOLD_BLOCK_HEAD) && !t.startsWith(SUMMARY_HEAD));
        }
        return false;
    }

    /** 手动压缩触发结果：COMPACTED=已完成压缩；NOTHING_TO_COMPACT=无可压缩内容；BUSY=已有压缩进行中；FAILED=压缩失败（详情见日志与 COMPACT_FAIL 检查点）。 */
    public enum CompactOutcome { COMPACTED, NOTHING_TO_COMPACT, BUSY, FAILED }

    private void compactIfNeeded() {
        // 叫停后的回合让路：压缩不再占用回合线程（锁归还与后续消息不受分钟级摘要拖累）
        if (stopRequested()) {
            return;
        }
        List<ChatMessage> current = messages.get();
        double threshold = effectiveThresholdTokens();
        // 强制门：provider 已判超限——水位只信模型返回与 provider 拒绝，本地一概不估
        boolean forced = contextOverflowSeen;
        // 触发条件取「或」：真实锚点越线（模型返回用量，唯一可信）· 条数越线（超大窗口模型的现实路径）。
        // 无锚（realContextTokens=0）不触发 token 线，靠条数线与 overflow 链路兜底。
        boolean overTokens = realContextTokens > 0 && realContextTokens >= threshold;
        boolean overCount = current.size() >= COMPACT_TRIGGER_MESSAGES;
        if (!overTokens && !overCount && !forced) {
            return;
        }
        if (current.size() <= KEEP_RECENT / 2) {
            return;
        }
        // 强制门绕过退避与成功冷却：provider 都报超限了，任何节流都只会让下一轮请求继续被拒
        if (!forced && System.currentTimeMillis() < noCompactBeforeAt) {
            return;
        }
        if (!compacting.compareAndSet(false, true)) {
            return;
        }
        String reason = forced ? "context-overflow" : overTokens ? "token-line" : "count-line";
        try {
            doFold(current, false, reason);
        } catch (CompactionStoppedException stopped) {
            // 叫停让路：不计失败退避、不写 COMPACT_FAIL 检查点（与真失败区分，避免退避拖累后续压缩）
            log.info("会话已叫停，折叠让路中止（不重试不退避）: id={}", memoryId);
        } catch (Exception e) {
            handleCompactionFailure(current, e);
        } finally {
            compacting.set(false);
        }
    }

    /**
     * 手动触发压缩（前端「立即压缩记忆」）：绕过水位线、成功/失败冷却，
     * 但保留 compacting 互斥与结构守卫（窗口太薄/增量过小 → 无事可做）。
     * 同步执行：摘要完成或失败才返回，进度事件照常经 listener 推送。
     */
    public CompactOutcome compactNow() {
        if (!compacting.compareAndSet(false, true)) {
            return CompactOutcome.BUSY;
        }
        try {
            List<ChatMessage> current = messages.get();
            if (current.size() <= KEEP_RECENT / 2) {
                return CompactOutcome.NOTHING_TO_COMPACT;
            }
            return doFold(current, true, "manual") ? CompactOutcome.COMPACTED : CompactOutcome.NOTHING_TO_COMPACT;
        } catch (CompactionStoppedException stopped) {
            // 手动压缩恰逢会话叫停：不算失败（无退避/无检查点），用户重按即可
            log.info("手动压缩遇会话叫停，让路中止: id={}", memoryId);
            return CompactOutcome.FAILED;
        } catch (Exception e) {
            handleCompactionFailure(messages.get(), e);
            return CompactOutcome.FAILED;
        } finally {
            compacting.set(false);
        }
    }

    /** 压缩失败统一收尾：连续失败退避 + COMPACT_FAIL 检查点 + failed 事件。 */
    private void handleCompactionFailure(List<ChatMessage> current, Exception e) {
        consecutiveFailures = Math.min(consecutiveFailures + 1, 10);
        long backoff = Math.min(COMPACT_FAILURE_BACKOFF_MS << (consecutiveFailures - 1), MAX_COMPACT_BACKOFF_MS);
        noCompactBeforeAt = System.currentTimeMillis() + backoff;
        log.warn("记忆压缩失败（保留原窗口，{} 秒后重试）: id={} error={}",
                backoff / 1000, memoryId, e.getMessage());
        recordCompactionFailure(current, e);
        refreshWindowCache();
        notify(new CompactionEvent("compaction_failed", current.size(), estimateTokens(current),
                0, 0, 0, 0, cachedWindow, 0, null));
    }

    /**
     * 摘要失败落库：一行 COMPACT_FAIL 检查点（messages 空、summary 存诊断）。
     * 失败本身不可怕，黑盒才可怕——2026-12-06 事故里摘要连败无一落痕，DB 只见 49 连硬裁，
     * 事后复盘只能靠反推。每次失败一行轻量记录，失败原因从此可查。
     */
    private void recordCompactionFailure(List<ChatMessage> current, Exception e) {
        if (checkpointStore == null) {
            return;
        }
        try {
            String diag = "摘要失败：输入 " + current.size() + " 条/约 "
                    + sumTextLength(current) + " 字符，原因: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            checkpointStore.save(String.valueOf(memoryId), MemoryCheckpointStore.KIND_COMPACT_FAIL,
                    List.of(), 0, diag);
        } catch (Exception ex) {
            log.debug("压缩失败记录落库失败（忽略）: id={} error={}", memoryId, ex.getMessage());
        }
    }

    /**
     * 折叠执行（增量，BC fold）：只摘要「最后一块之后 → 保留区起点」的新增区间，产出一条新块
     * 追加到块序列尾部；被折叠原文整段归档 KIND_COMPACT 检查点。窗口恒含 user 消息由
     * keepFromFor 的当前回合钳制保证（保留区起点 ≤ 最后一条 UserMessage）。写回保留区从快照
     * 边界起取：折叠期间新增的消息全部留在保留区，一条不丢。manual=true（手动触发）绕过防抖。
     * 返回是否真的折叠了。reason=触发原因（token-line/count-line/manual/context-overflow），随进度事件透传前端展示。
     */
    private boolean doFold(List<ChatMessage> current, boolean manual, String reason) {
        boolean hasSystem = !current.isEmpty() && current.get(0) instanceof SystemMessage;
        int oldFrom = hasSystem ? 1 : 0;
        int blockEnd = lastFoldBlockIndex(current, oldFrom) + 1;   // 块序列尾部
        int keepFrom = keepFromFor(current);
        if (keepFrom <= blockEnd) {
            return false;
        }
        int estBefore = estimatedTokens();
        List<ChatMessage> incrementMessages = new ArrayList<>(current.subList(blockEnd, keepFrom));
        // 折叠区体量按字符数计（纯数据口径，非 token 换算——token ≠ 字符，本地不算）
        int regionChars = 0;
        for (ChatMessage m : incrementMessages) {
            regionChars += ChatMessageText.textLength(m);
        }
        // 增量太小不值得一次 LLM 摘要调用：留着，等攒够再折（防抖；手动触发绕过）
        if (!manual && regionChars < MIN_SUMMARY_REGION_CHARS) {
            noCompactBeforeAt = System.currentTimeMillis() + SKIP_COOLDOWN_MS;
            log.debug("折叠增量过小，跳过: id={} 展示水位={} 折叠区 {} 字符", memoryId, estBefore, regionChars);
            return false;
        }
        log.info("开始折叠会话记忆: id={} 总 {} 条（展示水位 {}，折叠区 {} 条 ≈{} 字符）",
                memoryId, current.size(), estBefore, keepFrom - blockEnd, regionChars);
        refreshWindowCache();
        notify(new CompactionEvent("compacting", current.size(), estBefore, 0, 0, 0,
                regionChars, cachedWindow, 0, reason));

        // 摘要输出上限的体量参数按 CJK 口径传字符数（汉字 ~1 token/字），保持旧上限尺度
        String currentTask = currentTaskText();
        String summary;
        try {
            summary = summarize(incrementMessages, currentTask, regionChars);
        } catch (IllegalStateException chunkFailed) {
            // 分块摘要失败（超时/模型错误）以异常上行：转入机械兜底而非整体作废走退避
            log.info("LLM 分块摘要失败，转入机械兜底: id={} error={}", memoryId, chunkFailed.getMessage());
            summary = null;
        }
        if (summary == null || summary.isBlank() || !isValidSummary(summary)) {
            // LLM 摘要失败或产物不合格（三闸拒收：残句/复读/跑题）→ 机械兜底（hermes 的
            // deterministic fallback summary 口径）：正则收割用户诉求/动作/工具调用/文件/报错，
            // 套 FOLD_PROMPT 同款小节结构。原实现整次作废走退避——慢网关下
            // 「超时→退避→输入更大→再超时」无限循环（2026-12-13 会话 1797077756117-3tlpwp
            // 实证）。机械块虽粗但保证压缩落盘、水位立即回落；全无锚点（无诉求、无动作、
            // 无工具调用）才保留原失败路径。
            if (summary != null && !summary.isBlank()) {
                log.warn("LLM 摘要未过验证三闸（残句/复读/跑题），改道机械兜底: id={} 摘要前 80 字: {}",
                        memoryId, summary.strip().substring(0, Math.min(80, summary.strip().length())));
            }
            summary = buildMechanicalFallbackSummary(incrementMessages, currentTask);
            if (summary == null) {
                log.info("折叠摘要为空/失败且无机械锚点可收割，跳过本次折叠: id={}", memoryId);
                throw new IllegalStateException("折叠摘要为空");
            }
            log.warn("LLM 摘要失败，采用机械兜底摘要（{} 字符）继续折叠: id={}", summary.length(), memoryId);
        }
        consecutiveFailures = 0;
        // 折叠成功即认为窗口已回到可控水位：清掉 provider 超限信号，避免每轮都强制折
        contextOverflowSeen = false;
        // 旧锚已不描述折叠后的上下文：清零等下一轮真实上报再武装（防每 60s 空折）
        resetAnchors();
        // 成功冷却：至多每分钟折叠一次（锚点触发天然一次性，冷却只压频率上限）
        noCompactBeforeAt = System.currentTimeMillis() + SUCCESS_COOLDOWN_MS;
        // 归档失败会抛出：宁可不折叠，也不能在没有检查点的情况下丢原文
        int checkpointSeq = archive(incrementMessages, MemoryCheckpointStore.KIND_COMPACT, summary);

        List<ChatMessage> latest;
        List<ChatMessage> next;
        // CAS 写回：折叠期间若有 add 先写入，新增消息只会追加在尾部（下标不变），
        // 块序列前缀 [0, blockEnd) 原样保留，保留区从快照边界起取
        do {
            latest = messages.get();
            boolean lHasSystem = !latest.isEmpty() && latest.get(0) instanceof SystemMessage;
            int lOldFrom = lHasSystem ? 1 : 0;
            int lBlockEnd = lastFoldBlockIndex(latest, lOldFrom) + 1;
            next = new ArrayList<>(latest.subList(0, Math.min(lBlockEnd, latest.size())));
            int foldSeq = lBlockEnd - lOldFrom + 1;
            next.add(new AiMessage(foldBlockText(foldSeq, regionChars, summary, checkpointSeq)));
            int from = Math.max(lBlockEnd, Math.min(keepFrom, latest.size()));
            next.addAll(latest.subList(from, latest.size()));
        } while (!messages.compareAndSet(latest, next));
        persist();
        log.info("会话记忆已折叠: id={} {} 条 → {} 条（展示水位 {} → {}，折叠区 {} 字符 → 块 {} 字符）",
                memoryId, latest.size(), next.size(), estBefore, estimateTokens(next), regionChars, summary.length());
        log.info("折叠原文已归档为检查点 #{}: id={}", checkpointSeq, memoryId);
        notify(new CompactionEvent("compacted", latest.size(), estBefore,
                next.size(), estimateTokens(next), checkpointSeq, regionChars, cachedWindow, 0, reason));
        return true;
    }

    // ==================== 机械兜底摘要（hermes deterministic fallback 口径） ====================

    /** 机械锚点：文件路径（含扩展名，Windows/Unix 分隔符都收；hermes 同款正则思路）。 */
    private static final java.util.regex.Pattern MECHANICAL_FILE_PATTERN = java.util.regex.Pattern
            .compile("[\\w./\\\\-]+/\\w[\\w.-]*\\.(?:java|ts|tsx|js|jsx|rs|md|yaml|yml|json|toml|sh|py"
                    + "|xml|html|css|sql|kt|go|properties|bat|ps1)");

    /** 机械锚点：报错关键词——Error/Exception 类名片段，或中文「失败/超时/异常/拒绝/未找到」片段。 */
    private static final java.util.regex.Pattern MECHANICAL_ERROR_PATTERN = java.util.regex.Pattern
            .compile("\\b(?:[A-Z][a-zA-Z]{2,}(?:Error|Exception)|ENOSPC|EACCES|SIGKILL|Traceback)\\b[^\n]{0,80}"
                    + "|(?:失败|超时|异常|拒绝|未找到)[^\n]{0,60}");

    /** 各类机械锚点的容量上限（满员即停收，防一条超大摘要）。 */
    private static final int MECHANICAL_ANCHOR_CAP = 12;
    /** 机械摘要单条锚点的最大字符数。 */
    private static final int MECHANICAL_ANCHOR_MAX_CHARS = 200;
    /** 机械摘要阻塞项（报错片段）上限：与 FOLD_PROMPT【进度·阻塞】的容量一致。 */
    private static final int MECHANICAL_BLOCKER_CAP = 5;

    /**
     * 机械兜底摘要（hermes 的 deterministic fallback summary 口径，零 LLM）：正则收割
     * 用户诉求/助手动作/工具调用/文件路径/报错五类锚点，套 FOLD_PROMPT 同款小节结构——
     * 模型后续轮次拿到的块结构一致。没有任何诉求/动作/工具调用锚点时返回 null
     * （无信息量的空块不如不压，保留原失败路径走退避）。
     */
    private String buildMechanicalFallbackSummary(List<ChatMessage> region, String currentTask) {
        java.util.Set<String> files = new java.util.LinkedHashSet<>();
        List<String> userAsks = new ArrayList<>();
        List<String> toolCalls = new ArrayList<>();
        List<String> actions = new ArrayList<>();
        java.util.Set<String> blockers = new java.util.LinkedHashSet<>();
        for (ChatMessage m : region) {
            if (m instanceof ToolExecutionResultMessage tr) {
                if (!isDegraded(tr)) {
                    toolCalls.add(mechanicalLine(tr.toolName(), tr.text()));
                }
            } else {
                String text = ChatMessageText.fullText(m);
                if (m instanceof UserMessage) {
                    // 占位降级行不是用户说的话（原文已归档检查点），不进【目标】
                    if (!text.startsWith(DEGRADE_MARK)) {
                        userAsks.add(mechanicalLine(null, text));
                    }
                } else if (m instanceof AiMessage ai) {
                    if (ai.hasToolExecutionRequests()) {
                        for (dev.langchain4j.agent.tool.ToolExecutionRequest req : ai.toolExecutionRequests()) {
                            toolCalls.add(mechanicalLine(req.name(), req.arguments()));
                        }
                    } else if (ai.text() != null && !ai.text().isBlank()
                            && !ai.text().startsWith(FOLD_BLOCK_HEAD)) {
                        actions.add(mechanicalLine(null, ai.text()));
                    }
                }
            }
            collectMechanicalAnchors(ChatMessageText.fullText(m), files, blockers);
        }
        if (userAsks.isEmpty() && actions.isEmpty() && toolCalls.isEmpty()) {
            return null;
        }
        // 套 FOLD_PROMPT 同款小节结构（占位行说明是机械生成，模型知道该去检查点找细节）
        StringBuilder sb = new StringBuilder("（本块由机械兜底生成：摘要模型失败，本机正则收割关键信息，"
                + "无叙述细节，原文已归档检查点，需要细节时调用 recallHistory 工具检索）\n");
        sb.append("【目标】").append(userAsks.isEmpty() ? "无" : userAsks.get(userAsks.size() - 1)).append('\n');
        sb.append("【约束与偏好】无\n");
        sb.append("【进度·已完成】").append(joinedPreview(actions, MECHANICAL_ANCHOR_CAP)).append('\n');
        sb.append("【进度·进行中】").append(currentTask == null || currentTask.isBlank()
                ? "无" : mechanicalLine(null, currentTask)).append('\n');
        sb.append("【进度·阻塞】").append(joinedPreview(List.copyOf(blockers), MECHANICAL_BLOCKER_CAP)).append('\n');
        sb.append("【关键决定】无\n");
        sb.append("【下一步】接续时先调用 recallHistory 检索检查点原文，恢复细节上下文\n");
        sb.append("【关键上下文】文件: ").append(joinedPreview(List.copyOf(files), MECHANICAL_ANCHOR_CAP))
                .append("；工具调用: ").append(joinedPreview(toolCalls, MECHANICAL_ANCHOR_CAP));
        return sb.toString();
    }

    /** 锚点单条净化：压平换行 + 截断 + 报错识别加 FAILED 标（hermes 口径：失败动作不能压成成功）。 */
    private static String mechanicalLine(String toolName, String raw) {
        String text = raw == null ? "" : raw.replace('\n', ' ').strip();
        if (text.length() > MECHANICAL_ANCHOR_MAX_CHARS) {
            text = text.substring(0, MECHANICAL_ANCHOR_MAX_CHARS) + "…";
        }
        String prefix = toolName == null || toolName.isBlank() ? "" : "[" + toolName + "] ";
        String suffix = raw != null && MECHANICAL_ERROR_PATTERN.matcher(raw).find() ? "（FAILED）" : "";
        return prefix + text + suffix;
    }

    /** 单条文本的文件/报错锚点收割（各自封顶，满员即跳过）。 */
    private static void collectMechanicalAnchors(String text, java.util.Set<String> files,
                                                 java.util.Set<String> blockers) {
        if (text == null || text.isEmpty()) {
            return;
        }
        java.util.regex.Matcher fm = MECHANICAL_FILE_PATTERN.matcher(text);
        while (fm.find() && files.size() < MECHANICAL_ANCHOR_CAP) {
            files.add(fm.group());
        }
        java.util.regex.Matcher em = MECHANICAL_ERROR_PATTERN.matcher(text);
        while (em.find() && blockers.size() < MECHANICAL_BLOCKER_CAP) {
            blockers.add(em.group().strip());
        }
    }

    /** 空列表显示「无」，非空取前 limit 条分号拼接，超出注明「其余略」。 */
    private static String joinedPreview(List<String> items, int limit) {
        if (items.isEmpty()) {
            return "无";
        }
        String joined = String.join("；", items.subList(0, Math.min(limit, items.size())));
        return items.size() > limit ? joined + "…（其余略）" : joined;
    }

    private int archive(List<ChatMessage> dropped, String kind, String summary) {
        if (checkpointStore == null || dropped.isEmpty()) {
            return 0;
        }
        // 体量按字符数计（纯数据口径，非 token 换算）
        int chars = 0;
        for (ChatMessage m : dropped) {
            chars += ChatMessageText.textLength(m);
        }
        return checkpointStore.save(String.valueOf(memoryId), kind, dropped, chars, summary);
    }

    /** 最后一条折叠块的下标（含 legacy 大摘要；从 oldFrom 向前扫，遇非块即停）；无块返回 oldFrom-1。 */
    static int lastFoldBlockIndex(List<ChatMessage> list, int oldFrom) {
        int idx = oldFrom - 1;
        for (int i = oldFrom; i < list.size(); i++) {
            ChatMessage m = list.get(i);
            if (!(m instanceof AiMessage ai) || ai.text() == null
                    || !(ai.text().startsWith(FOLD_BLOCK_HEAD) || ai.text().startsWith(SUMMARY_HEAD))) {
                break;
            }
            idx = i;
        }
        return idx;
    }

    /** 窗口头部折叠块条数（含 legacy 大摘要；跳过首位 system 后向前扫，遇非块即停）。 */
    static int countFoldBlocks(List<ChatMessage> list) {
        int oldFrom = !list.isEmpty() && list.get(0) instanceof SystemMessage ? 1 : 0;
        return lastFoldBlockIndex(list, oldFrom) - oldFrom + 1;
    }

    /** 折叠块消息文本：序号 + 覆盖体量（字符）+ 检查点指引 + 摘要正文（模型据此知道块覆盖范围与回捞入口）。 */
    static String foldBlockText(int seq, int regionChars, String summary, int checkpointSeq) {
        String head = FOLD_BLOCK_HEAD + seq + "】覆盖约 " + regionChars + " 字符的早期对话";
        if (checkpointSeq > 0) {
            head += "，原文已归档为检查点 #" + checkpointSeq + "，需要细节时调用 recallHistory 工具检索";
        }
        return head + "：\n" + summary;
    }

    // ==================== 进行中任务注入（PLAN-LONG-TASK） ====================

    /** 进行中任务文本供给器：压缩摘要时才调用（返回当前活跃回合的用户消息）；可空。 */
    private volatile java.util.function.Supplier<String> currentTaskSupplier;

    /** 挂/摘进行中任务供给器（流式链路开工挂上、收尾摘除；供给器内部自行查询活跃回合）。 */
    public void setCurrentTaskSupplier(java.util.function.Supplier<String> supplier) {
        this.currentTaskSupplier = supplier;
    }

    /**
     * 已读保护探针（可空）：窗口内会话读过文件时为 true。planDegrade 据此跳过 readFile
     * 结果的占位降级（AssistantRegistry 构建记忆时回填 FileTools::wasReadRecently）。
     */
    private volatile java.util.function.BooleanSupplier recentReadProbe;

    /** 挂/摘已读保护探针；传 null 即摘除（探针抛错按「无保护」处理，不阻断降级）。 */
    public void setRecentReadProbe(java.util.function.BooleanSupplier probe) {
        this.recentReadProbe = probe;
    }

    /** 安全取探针结果（抛错按无保护处理）。 */
    private boolean recentlyRead() {
        java.util.function.BooleanSupplier p = recentReadProbe;
        try {
            return p != null && p.getAsBoolean();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 停止信号探针（可空）：会话被叫停时压缩立即让路。压缩同步跑在回合线程上且总预算可达
     * SUMMARY_TIMEOUT_MS，叫停后的幽灵回合若卡在压缩里：锁无人归还（收尾器尚未登记、
     * 看门狗无从谈起）、后续消息全部撞 busy——2026-12-08 事故：压缩 120s 期间前端
     * blockedByStopped 自动排队重发刷了上百条 chatStream。探针由 HiMateService 在拿锁后
     * 挂上、流收尾/同步路径解除；探针抛错按「未叫停」处理，不阻断压缩。
     */
    private volatile java.util.function.BooleanSupplier stopCheck;

    /** 挂/摘停止信号探针；传 null 即摘除。 */
    public void setStopCheck(java.util.function.BooleanSupplier check) {
        this.stopCheck = check;
    }

    /** 安全取停止探针结果（抛错按未叫停处理）。 */
    private boolean stopRequested() {
        java.util.function.BooleanSupplier c = stopCheck;
        try {
            return c != null && c.getAsBoolean();
        } catch (Exception e) {
            return false;
        }
    }

    /** 会话叫停让路：压缩被停止信号打断（不计失败退避、不写 COMPACT_FAIL 检查点）。 */
    private static final class CompactionStoppedException extends RuntimeException {
    }

    /** 安全取当前任务文本（供给器抛错按无任务处理，不阻断压缩）。 */
    private String currentTaskText() {
        java.util.function.Supplier<String> s = currentTaskSupplier;
        if (s == null) {
            return null;
        }
        try {
            return s.get();
        } catch (Exception e) {
            log.debug("进行中任务供给失败（忽略）: id={} error={}", memoryId, e.getMessage());
            return null;
        }
    }

    private void notify(CompactionEvent event) {
        if (listener == null) {
            return;
        }
        try {
            listener.onCompaction(event);
        } catch (Exception e) {
            log.debug("压缩进度通知失败: id={} error={}", memoryId, e.getMessage());
        }
    }

    /** 旧消息 → transcript → 模型摘要；超预算分块，任何一块失败则整体返回 null。currentTask 非空时注入摘要输入（保证摘要带上进行中任务）。 */
    private String summarize(List<ChatMessage> oldMessages, String currentTask, int incrementTok) {
        List<List<ChatMessage>> chunks = splitChunks(oldMessages);
        if (chunks.isEmpty()) {
            return null;
        }

        ModelProfileRef ref = profileSupplier.apply(null);
        if (ref == null || ref.profile() == null) {
            log.debug("无可用摘要档案，跳过压缩: id={}", memoryId);
            return null;
        }
        // 优先流式：GLM 等网关同步大输入请求实测 >120s 必超时，流式 token 持续回流不吃空闲超时
        // （事故实证：主对话流式 2s 级返回，同步摘要 6+ 次全部 120s 超时）。档案关流式或无
        // 流式构建器时回退同步（兼容个别不支持流式的网关）。
        SummaryCall call = null;
        if (ref.profile().streamingEnabled() && ref.streamingModelBuilder() != null) {
            try {
                dev.langchain4j.model.chat.StreamingChatModel model =
                        ref.streamingModelBuilder().apply(ref.profile());
                call = (prompt, remainingMs) -> callStreaming(model, prompt, remainingMs);
            } catch (Exception e) {
                log.warn("压缩摘要流式模型构建失败（回退同步）: id={} error={}", memoryId, e.getMessage());
            }
        }
        if (call == null) {
            ChatModel model;
            try {
                model = ref.modelBuilder().apply(ref.profile());
            } catch (Exception e) {
                log.warn("压缩摘要模型构建失败: id={} error={}", memoryId, e.getMessage());
                return null;
            }
            call = (prompt, remainingMs) -> callSync(model, prompt, remainingMs);
        }

        // 块太多时：首块（含上一轮摘要，是最早内容的浓缩）+ 最近的若干块；中间的块只归档不进摘要
        int total = chunks.size();
        int tailFrom = Math.max(1, total - (MAX_SUMMARY_CHUNKS - 1));
        // 并行摘要 + 每块独立限时：原实现串行且全部分块共享一个总 deadline——首块吃满
        // summaryTimeoutMs 就「摘要块 1/N 失败」全盘报废（实测 166 条×5 块，第 1 块 120s
        // 超时 → 退避 60s 重试 → 循环失败）。并行后墙钟 ≈ 最慢单块；池大小覆盖
        // MAX_SUMMARY_CHUNKS，多会话并发压缩超队列时退化为调用线程内联执行。
        // 输出上限自适应折叠区体量（BC 实测保留率 ~1/8 ×2 余量），替换旧写死的 600 字；
        // 上限 8000 与中等增量联动（保留率 16%），旧 3000 在大增量下只剩 6%（丢细节 → 重复调查）
        int charLimit = Math.max(400, Math.min(SUMMARY_MAX_CHARS, incrementTok / 4));
        record ChunkJob(int index, List<ChatMessage> chunk, String task) {}
        List<ChunkJob> jobs = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            if (i != 0 && i < tailFrom) {
                continue;
            }
            // 叫停让路：提交前检查（等待中的块由 getWithStop 切片检查兜住）
            if (stopRequested()) {
                throw new CompactionStoppedException();
            }
            // 进行中任务注入首块输入：压缩发生时用户正在做的任务，模型必须保留其目标与进展
            jobs.add(new ChunkJob(i, chunks.get(i), i == 0 ? currentTask : null));
        }
        List<java.util.concurrent.CompletableFuture<String>> futures = new ArrayList<>(jobs.size());
        final SummaryCall summaryCall = call; // call 非有效 final（流式/同步二选一赋值），lambda 捕获终值
        // 分块层专用执行器：与内层 callSync 的 SUMMARY_EXECUTOR 隔离——两层共用同一有界池
        // 会线程饥饿死锁（外层 4 job 占满池，等内层任务出队；内层排队等外层释放，120s 互等超时）
        java.util.concurrent.ExecutorService chunkExecutor =
                java.util.concurrent.Executors.newFixedThreadPool(
                        Math.min(jobs.size(), MAX_SUMMARY_CHUNKS),
                        r -> {
                            Thread t = new Thread(r, "memory-summary-chunk");
                            t.setDaemon(true);
                            return t;
                        });
        try {
            for (ChunkJob job : jobs) {
                try {
                    futures.add(java.util.concurrent.CompletableFuture.supplyAsync(
                            () -> summarizeChunk(summaryCall, job.chunk, summaryTimeoutMs, job.task, charLimit),
                            chunkExecutor));
                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                    // 执行器已关（并发压缩同会话被 finally 关闭）：按失败处理，语义同单块失败
                    futures.add(java.util.concurrent.CompletableFuture.failedFuture(rejected));
                }
            }
            // 按块序号归并（并行执行不改拼接顺序）；任一块失败整次压缩失败（语义与串行版一致，
            // 失败诊断带块序号随异常上行落 COMPACT_FAIL 检查点）
            StringBuilder merged = new StringBuilder();
            int summarized = 0;
            for (int k = 0; k < jobs.size(); k++) {
                String part;
                try {
                    part = futures.get(k).join();
                } catch (java.util.concurrent.CompletionException ce) {
                    Throwable cause = ce.getCause() == null ? ce : ce.getCause();
                    if (cause instanceof CompactionStoppedException stopped) {
                        throw stopped;
                    }
                    part = null;
                }
                if (part == null) {
                    throw new IllegalStateException("摘要块 " + (jobs.get(k).index + 1) + "/" + total
                            + " 失败（超时或模型错误，原因见前序日志）");
                }
                summarized++;
                if (total > 1) {
                    merged.append("〔第 ").append(summarized).append(" 段〕");
                }
                merged.append(part).append('\n');
            }
            int skipped = total - summarized;
            if (skipped > 0) {
                merged.append("（另有 ").append(skipped).append(" 段较早的对话未纳入摘要，原文在检查点里，可用 recallHistory 检索）\n");
            }
            return merged.toString().trim();
        } finally {
            // 立即打断还在跑的分块任务（正常路径此时已全部完成；异常路径防幽灵任务占线程）
            chunkExecutor.shutdownNow();
        }
    }

    /** 单块摘要执行器：prompt → 摘要文本；在 {@code remainingMs} 内未回/失败返回 null（实现内记日志）。 */
    @FunctionalInterface
    private interface SummaryCall {
        String call(String prompt, long remainingMs);
    }

    /**
     * 一块摘要；超出 {@code budgetMs}（从现在起的时间预算，并行分块下每块独立计时）
     * 没回就放弃这一块（整次压缩随之失败）。currentTask 非空时置顶注入该块输入。
     */
    private String summarizeChunk(SummaryCall call, List<ChatMessage> chunk, long budgetMs, String currentTask,
                                  int charLimit) {
        if (budgetMs <= 0) {
            log.warn("压缩摘要超时（时间预算 {} ms 无效）: id={}", budgetMs, memoryId);
            return null;
        }
        String transcript = transcript(chunk);
        if (currentTask != null && !currentTask.isBlank()) {
            transcript = "【进行中的任务（压缩发生时用户正在进行，摘要务必保留其目标与已知进展）】"
                    + currentTask.strip() + "\n\n" + transcript;
        }
        String prompt = FOLD_PROMPT.formatted(charLimit, transcript);
        return call.call(prompt, budgetMs);
    }

    /** 流式摘要：发起即返回（HTTP 客户端异步回调），token 持续回流不吃同步空闲超时；分片顺手累积，超时可用部分文本。 */
    private String callStreaming(dev.langchain4j.model.chat.StreamingChatModel model, String prompt, long remainingMs) {
        java.util.concurrent.CompletableFuture<String> future = new java.util.concurrent.CompletableFuture<>();
        StringBuilder partial = new StringBuilder();
        try {
            model.chat(prompt, new dev.langchain4j.model.chat.response.StreamingChatResponseHandler() {
                @Override
                public void onPartialResponse(String token) {
                    // 正常路径无需拼接（onCompleteResponse 带完整 AiMessage）；累积只为超时兜底
                    if (token != null && partial.length() < PARTIAL_ACCUMULATION_CAP) {
                        partial.append(token);
                    }
                }

                @Override
                public void onCompleteResponse(dev.langchain4j.model.chat.response.ChatResponse response) {
                    var ai = response == null ? null : response.aiMessage();
                    future.complete(ai == null ? null : ai.text());
                }

                @Override
                public void onError(Throwable error) {
                    future.completeExceptionally(error);
                }
            });
        } catch (Exception e) {
            log.warn("压缩摘要流式发起失败: id={} error={}", memoryId, e.getMessage());
            return null;
        }
        return awaitStreamingSummary(future, partial, remainingMs);
    }

    /** 部分摘要的累积上限（防失控流把内存吃爆）：超出的分片直接丢弃，正文本来就有 600 字要求。 */
    private static final int PARTIAL_ACCUMULATION_CAP = 20_000;

    /**
     * 流式限时等待：超时但已回流 ≥{@link #MIN_PARTIAL_SUMMARY_CHARS} 字时采用部分摘要，
     * 不全盘作废——「残缺摘要 + 检查点指引」远好于「窗口原样膨胀，等退避后面对更大输入再超时」。
     */
    private String awaitStreamingSummary(java.util.concurrent.CompletableFuture<String> call,
                                         StringBuilder partial, long remainingMs) {
        String out;
        try {
            out = getWithStop(call, remainingMs);
        } catch (java.util.concurrent.TimeoutException e) {
            call.cancel(true);   // 尽力打断还在跑的调用；打不断也只是后台多跑一会儿
            if (partial.length() >= MIN_PARTIAL_SUMMARY_CHARS) {
                log.warn("压缩摘要超时，采用已回流的部分摘要（{} 字符）: id={}", partial.length(), memoryId);
                return partial.append(PARTIAL_SUMMARY_TAIL).toString().trim();
            }
            log.warn("压缩摘要调用超时（{} ms）: id={}", remainingMs, memoryId);
            return null;
        } catch (CompactionStoppedException stopped) {
            // 让路异常上抛：不得被下方 catch (Exception) 吞成「压缩失败」
            throw stopped;
        } catch (Exception e) {
            log.warn("压缩摘要调用失败: id={} error={}", memoryId, e.getMessage());
            return null;
        }
        return out == null ? null : out.trim();
    }

    /** 同步摘要兜底：有界线程池执行（饱和按失败处理），超时打断等待（打不断也只是后台多跑一会儿）。 */
    private String callSync(ChatModel model, String prompt, long remainingMs) {
        java.util.concurrent.CompletableFuture<String> call;
        try {
            call = java.util.concurrent.CompletableFuture.supplyAsync(() -> model.chat(prompt), SUMMARY_EXECUTOR);
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            // 线程池有界且已饱和：按本次摘要失败处理（保留原窗口，退避后重试）
            log.warn("压缩摘要线程池已饱和，跳过本次压缩: id={}", memoryId);
            return null;
        }
        return awaitSummary(call, remainingMs);
    }

    /** 统一的限时等待：超时/失败均按本次摘要失败处理（返回 null，退避后重试）。 */
    private String awaitSummary(java.util.concurrent.CompletableFuture<String> call, long remainingMs) {
        String out;
        try {
            out = getWithStop(call, remainingMs);
        } catch (java.util.concurrent.TimeoutException e) {
            call.cancel(true);   // 尽力打断还在跑的调用；打不断也只是后台多跑一会儿
            log.warn("压缩摘要调用超时（{} ms）: id={}", remainingMs, memoryId);
            return null;
        } catch (CompactionStoppedException stopped) {
            throw stopped;
        } catch (Exception e) {
            log.warn("压缩摘要调用失败: id={} error={}", memoryId, e.getMessage());
            return null;
        }
        return out == null ? null : out.trim();
    }

    /**
     * 限时等待摘要结果，期间按 {@link #STOP_POLL_SLICE_MS} 切片轮询停止信号：会话叫停即
     * cancel 底层调用并抛 {@link CompactionStoppedException} 让路（总预算内不再死等——
     * 2026-12-08 事故：摘要调用 118s 占住回合线程，锁归还与后续消息全部被拖死）。
     * 总时限耗尽抛 {@link java.util.concurrent.TimeoutException}，由调用方按原有超时分支处理。
     */
    private String getWithStop(java.util.concurrent.Future<String> call, long remainingMs)
            throws java.util.concurrent.TimeoutException, java.util.concurrent.ExecutionException,
            InterruptedException {
        long deadline = System.currentTimeMillis() + remainingMs;
        while (true) {
            long slice = Math.min(STOP_POLL_SLICE_MS, deadline - System.currentTimeMillis());
            if (slice <= 0) {
                throw new java.util.concurrent.TimeoutException();
            }
            try {
                return call.get(slice, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException sliceTimeout) {
                // 单片到点≠总超时：先看叫停，再看剩余预算
                if (stopRequested()) {
                    call.cancel(true);
                    throw new CompactionStoppedException();
                }
            }
        }
    }

    /** 按预算把待摘要消息切成连续的块（单条不会超预算：transcriptLine 已带单条上限）。 */
    static List<List<ChatMessage>> splitChunks(List<ChatMessage> messages) {
        List<List<ChatMessage>> chunks = new ArrayList<>();
        List<ChatMessage> current = new ArrayList<>();
        int used = 0;
        for (ChatMessage m : messages) {
            int len = ChatMessageText.transcriptLine(m).length() + 1;
            if (!current.isEmpty() && used + len > SUMMARY_INPUT_CHARS) {
                chunks.add(current);
                current = new ArrayList<>();
                used = 0;
            }
            current.add(m);
            used += len;
        }
        if (!current.isEmpty()) {
            chunks.add(current);
        }
        return chunks;
    }

    private static String transcript(List<ChatMessage> chunk) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : chunk) {
            sb.append(ChatMessageText.transcriptLineCompact(m)).append('\n');
        }
        return sb.toString();
    }

    // ==================== 摘要产物验证三闸（PLAN-AGENTSCOPE-BORROW T2） ====================

    /** 摘要产物的最小可信长度：低于此值视为无信息量垃圾（截断半截/空转）。 */
    static final int MIN_VALID_SUMMARY_CHARS = 50;
    /** 拒答类话术特征（锚定正文开头）：正常摘要以【目标】小节起手，不会以「很抱歉/作为AI」开头。 */
    private static final java.util.regex.Pattern GARBAGE_PREAMBLE = java.util.regex.Pattern.compile(
            "^(很抱歉|抱歉|作为.{0,6}(AI|助手|模型)|我无法|无法访问|不能访问)");

    /**
     * 摘要产物验证三闸（harness SummaryCollection.toValidatedSummary 口径，拒收≠失败）：
     * ①长度闸：空/低于 {@link #MIN_VALID_SUMMARY_CHARS} 字——空转或被截成残句；
     * ②复读闸：摘要把 transcript 标签当消息边界整段复读（防伪转义失效的兜底检测）；
     * ③跑题闸：模型没摘要反而输出拒答类话术（「很抱歉/作为 AI」）。
     * 任一命中返回 false——调用方改道机械兜底（调用成功但产物不合格与调用失败同路处理）。
     */
    static boolean isValidSummary(String summary) {
        if (summary == null) {
            return false;
        }
        String s = summary.strip();
        if (s.length() < MIN_VALID_SUMMARY_CHARS) {
            return false;
        }
        // 复读闸：≥3 行以 transcript 标签开头 = 模型在搬运而非摘要（正常摘要不会按行贴标签）
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?m)^\\[(user|assistant|system|工具结果|调用工具)")
                .matcher(s);
        int labeled = 0;
        while (m.find()) {
            labeled++;
        }
        return labeled < 3 && !GARBAGE_PREAMBLE.matcher(s).find();
    }

    /**
     * legacy 展示估算（无真实锚点时的兜底展示口径）：CJK 感知粗估，仅 {@link #estimatedTokens()}
     * 的展示兜底与单测断言用，禁止参与任何压缩/降级决策。
     */
    static int estimateTokens(List<ChatMessage> msgs) {
        int total = 0;
        for (ChatMessage m : msgs) {
            total += PER_MESSAGE_OVERHEAD + ChatMessageText.tokenEstimate(m);
        }
        return total;
    }

    /** 消息列表的字符总量（纯数据体量口径，非 token 换算）。 */
    private static int sumTextLength(List<ChatMessage> msgs) {
        int total = 0;
        for (ChatMessage m : msgs) {
            total += ChatMessageText.textLength(m);
        }
        return total;
    }
}
