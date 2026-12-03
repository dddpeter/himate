package com.example.digitalemployee.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * 意图分类遥测（Hello-Agents 第 12 章：分链路统计，第 9 章 9.3.5：记录分类统计）。
 *
 * <p>为意图分类链路提供结构化指标：各意图命中分布、LLM 兜底触发次数、
 * 解析失败/调用失败降级次数、分类耗时。全部进程内聚合，不依赖外部监控。
 * 指标可通过 {@code /api/v1/comate/metrics} 暴露。
 */
@Component
public class IntentTelemetry {

    private static final Logger log = LoggerFactory.getLogger(IntentTelemetry.class);

    private final Map<String, LongAdder> intentCounts = new ConcurrentHashMap<>();
    private final LongAdder llmFallbackTotal = new LongAdder();
    private final LongAdder llmParseFailTotal = new LongAdder();
    private final LongAdder llmCallFailTotal = new LongAdder();
    private final LongAdder llmLatencyTotalMs = new LongAdder();
    private final AtomicLong llmCallCount = new AtomicLong();

    /** 记录一次意图分类结果（含规则命中与 LLM 兜底的所有路径）。 */
    public void recordIntent(String intent) {
        intentCounts.computeIfAbsent(intent, k -> new LongAdder()).increment();
    }

    public void recordLlmFallback() {
        llmFallbackTotal.increment();
    }

    public void recordParseFail() {
        llmParseFailTotal.increment();
    }

    public void recordCallFail() {
        llmCallFailTotal.increment();
    }

    /** 记录一次 LLM 兜底分类的耗时（毫秒）。 */
    public void recordLlmLatency(long ms) {
        llmLatencyTotalMs.add(ms);
        llmCallCount.incrementAndGet();
    }

    public Map<String, Object> snapshot() {
        long total = intentCounts.values().stream().mapToLong(LongAdder::sum).sum();
        long calls = llmCallCount.get();
        return Map.of(
                "totalClassified", total,
                "intentCounts", intentCounts.entrySet().stream()
                        .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> e.getValue().sum())),
                "llmFallbackTotal", llmFallbackTotal.sum(),
                "llmParseFailTotal", llmParseFailTotal.sum(),
                "llmCallFailTotal", llmCallFailTotal.sum(),
                "llmAvgLatencyMs", calls == 0 ? 0L : llmLatencyTotalMs.sum() / calls);
    }
}
