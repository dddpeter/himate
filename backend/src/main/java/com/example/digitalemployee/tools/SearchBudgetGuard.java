package com.example.digitalemployee.tools;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.service.tool.ToolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 搜索预算守卫（Hello-Agents 第 4 章 4.2.3：循环硬性终止；第 14 章 14.3.2：工具调用监听）。
 *
 * <p>以 ToolExecutor 装饰器实现：包装真实执行器，对搜索类工具调用计数。
 * 超出 {@code maxSearches} 后不再执行真实工具，而是返回降级提示文本，
 * 让 LLM 基于已获信息收敛输出——比"依赖系统提示词软约束"可靠。
 *
 * <p>计数按会话隔离（memoryId），会话结束由编排层清理。
 *
 * <p>接入方式：LangChain4j 的 AiServices 工具执行链最终走 {@code ToolExecutor}，
 * 编排层通过 {@code DefaultToolExecutor} 包装注册（见 DigitalEmployeeService）。
 */
public class SearchBudgetGuard implements ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(SearchBudgetGuard.class);

    private final ToolExecutor delegate;
    private final int maxSearches;
    private final Map<String, AtomicInteger> counters = new ConcurrentHashMap<>();

    public SearchBudgetGuard(ToolExecutor delegate, int maxSearches) {
        this.delegate = delegate;
        this.maxSearches = maxSearches;
    }

    @Override
    public String execute(ToolExecutionRequest request, Object memoryId) {
        String toolName = request.name();
        if (!isSearchTool(toolName)) {
            return delegate.execute(request, memoryId);
        }
        String key = memoryId == null ? "_global" : memoryId.toString();
        int used = counters.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet();
        if (used > maxSearches) {
            log.warn("搜索预算耗尽: sessionId={} used={} max={}", key, used, maxSearches);
            return "【系统提示】搜索次数已达上限（" + maxSearches + " 次），不能再调用搜索工具。"
                    + "请立即基于已获取的信息整理并输出最终报告。";
        }
        return delegate.execute(request, memoryId);
    }

    private static boolean isSearchTool(String name) {
        return name != null && (name.contains("search") || name.contains("Search"));
    }

    /** 会话结束后清理计数。 */
    public void clearSession(String sessionId) {
        counters.remove(sessionId);
    }
}
