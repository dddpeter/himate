package top.dddpeter.himate.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import dev.langchain4j.web.search.WebSearchTool;

/**
 * 搜索工具显式门面 + 会话级搜索预算守卫。
 *
 * <p>为什么需要门面（工具描述治理，Hello-Agents 9.2.1）：
 * langchain4j-core 1.18 的 {@code WebSearchTool.searchWeb} 编译产物无
 * {@code MethodParameters} 属性，参数名反射回退为 {@code arg0}——spec 生成与
 * 执行绑定两侧一致自洽，但 {@code arg0} 对 LLM 是含糊参数名，部分模型
 * （deepseek-flash 实测）传参键名对不上，报 {@code searchTerms cannot be null or blank}。
 * 本门面用 {@code @P(name="query")} 显式声明参数名，实测 spec 输出 {@code query}。
 *
 * <p>预算守卫（Hello-Agents 4.2.3 循环硬终止）：会话 ID 由 {@code @ToolMemoryId} 注入
 * （框架在执行工具时把当前调用的 chatMemoryId 填入该参数，同步/流式链路均为 sessionId）。
 * 不能依赖 ThreadLocal：流式链路的工具执行发生在 langchain4j 异步线程上，ThreadLocal 绑定会丢失，
 * 导致预算守卫静默失效。memoryId 为 null 时回退 ThreadLocal（同步兜底）。
 */
public class GuardedSearchTool {

    private final WebSearchTool delegate;
    /** 预算提供器：动态读（AgentTuningSettings），界面改预算下一轮研究生效；保留 int 兼容构造。 */
    private final java.util.function.IntSupplier maxSearchesSupplier;
    /** 当前请求的会话 ID 提供器（编排层用 ThreadLocal 绑定）。 */
    private final java.util.function.Supplier<String> sessionIdSupplier;
    private final java.util.Map<String, java.util.concurrent.atomic.AtomicInteger> counters =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 计数器保留时长：过期条目在下次计数时顺手清掉，长期运行进程不无限增长。 */
    private static final long COUNTER_TTL_MS = 6 * 60 * 60 * 1000L;
    private final java.util.Map<String, Long> touchedAt =
            new java.util.concurrent.ConcurrentHashMap<>();

    public GuardedSearchTool(WebSearchTool delegate, int maxSearches,
                             java.util.function.Supplier<String> sessionIdSupplier) {
        this(delegate, () -> maxSearches, sessionIdSupplier);
    }

    public GuardedSearchTool(WebSearchTool delegate, java.util.function.IntSupplier maxSearchesSupplier,
                             java.util.function.Supplier<String> sessionIdSupplier) {
        this.delegate = delegate;
        this.maxSearchesSupplier = maxSearchesSupplier;
        this.sessionIdSupplier = sessionIdSupplier;
    }

    @Tool("联网搜索：根据搜索关键词查询网页，返回标题、链接与摘要列表。"
            + "每次只传一个聚焦的搜索词；获得足够信息后停止搜索，不要用相同关键词重复搜索。")
    public String webSearch(
            @P(value = "搜索关键词，必填且不能为空", name = "query") String query,
            @ToolMemoryId Object memoryId) {
        // 停止检查（真停止）：搜索含网络往返，入口拦一次
        StopCheck.throwIfStopped(memoryId);
        // @ToolMemoryId 由 langchain4j 注入（不计入工具 spec），流式/同步链路均可靠
        String sessionId = memoryId != null ? memoryId.toString() : sessionIdSupplier.get();
        if (sessionId != null) {
            long now = System.currentTimeMillis();
            // 顺手清理过期计数（6 小时前的会话预算不再占内存）
            touchedAt.entrySet().removeIf(e -> now - e.getValue() > COUNTER_TTL_MS);
            counters.keySet().retainAll(touchedAt.keySet());
            touchedAt.put(sessionId, now);
            int used = counters.computeIfAbsent(sessionId, k -> new java.util.concurrent.atomic.AtomicInteger())
                    .incrementAndGet();
            int maxSearches = maxSearchesSupplier.getAsInt();
            if (used > maxSearches) {
                return "【系统提示】搜索次数已达上限（" + maxSearches + " 次），不能再调用搜索工具。"
                        + "请立即基于已获取的信息整理并输出最终报告。";
            }
        }
        return delegate.searchWeb(query);
    }

    /** 会话结束后清理计数。 */
    public void clearSession(String sessionId) {
        counters.remove(sessionId);
        touchedAt.remove(sessionId);
    }

    /** 某会话已用搜索次数（预算进度展示用；未调用过返回 0）。 */
    public int used(String sessionId) {
        if (sessionId == null) {
            return 0;
        }
        java.util.concurrent.atomic.AtomicInteger counter = counters.get(sessionId);
        return counter == null ? 0 : counter.get();
    }

    /** 当前搜索预算上限（progress 事件展示用；动态读提供器）。 */
    public int maxSearches() {
        return maxSearchesSupplier.getAsInt();
    }
}
