package com.example.digitalemployee.search;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 搜索结果治理（Hello-Agents 第 14 章 14.4.1：去重+截断+缓存三件套）。
 *
 * <p>不依赖模型自律，在工具层保证进入 LLM 的搜索结果：
 * <ul>
 *   <li>URL 去重（同一次检索内与跨查询的近期缓存命中）</li>
 *   <li>每条 snippet 截断到上限，控制 Observation token 体积</li>
 *   <li>近期查询结果缓存（TTL），重复问题不重复出网</li>
 * </ul>
 *
 * <p>当前以工具形式包装 {@code WebSearchTool.searchWeb} 的输出做后处理；
 * 供编排层在把搜索 Observation 回灌给模型前调用。
 */
public class SearchResultsSanitizer {

    private static final Logger log = LoggerFactory.getLogger(SearchResultsSanitizer.class);

    /** 每条 snippet 最大字符数（约 1000 token，双语言混合估）。 */
    static final int MAX_SNIPPET_CHARS = 1200;

    private final int maxSnippetChars;
    /** 近期查询缓存：query → 格式化后的结果文本。 */
    private final Map<String, CacheEntry> queryCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final Duration cacheTtl;
    private final int cacheMaxEntries;

    private record CacheEntry(String formatted, long at) {}

    public SearchResultsSanitizer() {
        this(MAX_SNIPPET_CHARS, Duration.ofMinutes(5), 64);
    }

    public SearchResultsSanitizer(int maxSnippetChars, Duration cacheTtl, int cacheMaxEntries) {
        this.maxSnippetChars = maxSnippetChars;
        this.cacheTtl = cacheTtl;
        this.cacheMaxEntries = cacheMaxEntries;
    }

    /**
     * 对 WebSearchTool 输出的文本结果做治理：URL 去重 + snippet 截断。
     * 输入是 {@code WebSearchTool} 渲染后的纯文本（每行一个结果：title + url + snippet）。
     * 解析不出结构时原样截断返回，保证任何输入都有安全出口。
     */
    public String sanitize(String toolOutput) {
        if (toolOutput == null || toolOutput.isBlank()) {
            return "（搜索无结果）";
        }
        String[] lines = toolOutput.split("\n");
        Set<String> seenUrls = new HashSet<>();
        List<String> out = new ArrayList<>();
        int dropped = 0;
        for (String line : lines) {
            String url = extractUrl(line);
            if (url != null) {
                if (!seenUrls.add(url)) {
                    dropped++;
                    continue;
                }
            }
            out.add(truncate(line));
        }
        if (dropped > 0) {
            out.add("（已去重 " + dropped + " 条重复结果）");
        }
        return String.join("\n", out);
    }

    /** 近期相同查询直接命中缓存（含治理后结果），未过期不重复出网。 */
    public String cacheGet(String query) {
        CacheEntry e = queryCache.get(query == null ? "" : query.trim());
        if (e == null || System.currentTimeMillis() - e.at() > cacheTtl.toMillis()) {
            return null;
        }
        return e.formatted();
    }

    public void cachePut(String query, String formatted) {
        if (query == null || query.isBlank() || formatted == null) {
            return;
        }
        if (queryCache.size() >= cacheMaxEntries) {
            // 简单过期清理；容量仍超时移除最早条目
            queryCache.entrySet().removeIf(e -> System.currentTimeMillis() - e.getValue().at() > cacheTtl.toMillis());
            if (queryCache.size() >= cacheMaxEntries) {
                queryCache.keySet().stream().findFirst().ifPresent(queryCache::remove);
            }
        }
        queryCache.put(query.trim(), new CacheEntry(formatted, System.currentTimeMillis()));
    }

    private static String extractUrl(String line) {
        int idx = line.indexOf("http");
        if (idx < 0) {
            return null;
        }
        String rest = line.substring(idx);
        int end = rest.length();
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (Character.isWhitespace(c) || c == ')' || c == ']' || c == '，' || c == '。') {
                end = i;
                break;
            }
        }
        try {
            URI u = URI.create(rest.substring(0, end));
            String host = u.getHost() == null ? "" : u.getHost();
            return host + u.getPath();
        } catch (Exception e) {
            return rest.substring(0, end);
        }
    }

    private String truncate(String line) {
        return line.length() <= maxSnippetChars ? line : line.substring(0, maxSnippetChars) + "…";
    }
}
