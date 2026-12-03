package com.example.digitalemployee.tools;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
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
 * <p>预算守卫（Hello-Agents 4.2.3 循环硬终止）：调用方在构造时注入 memoryId 提供器，
 * 每次调用按会话计数，超 {@code maxSearches} 后返回降级提示，不再执行真实搜索。
 */
public class GuardedSearchTool {

    private final WebSearchTool delegate;
    private final int maxSearches;
    /** 当前请求的会话 ID 提供器（编排层用 ThreadLocal 绑定）。 */
    private final java.util.function.Supplier<String> sessionIdSupplier;
    private final java.util.Map<String, java.util.concurrent.atomic.AtomicInteger> counters =
            new java.util.concurrent.ConcurrentHashMap<>();

    public GuardedSearchTool(WebSearchTool delegate, int maxSearches,
                             java.util.function.Supplier<String> sessionIdSupplier) {
        this.delegate = delegate;
        this.maxSearches = maxSearches;
        this.sessionIdSupplier = sessionIdSupplier;
    }

    @Tool("联网搜索：根据搜索关键词查询网页，返回标题、链接与摘要列表。"
            + "每次只传一个聚焦的搜索词；获得足够信息后停止搜索，不要用相同关键词重复搜索。")
    public String webSearch(
            @P(value = "搜索关键词，必填且不能为空", name = "query") String query) {
        String sessionId = sessionIdSupplier.get();
        if (sessionId != null) {
            int used = counters.computeIfAbsent(sessionId, k -> new java.util.concurrent.atomic.AtomicInteger())
                    .incrementAndGet();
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
    }
}
