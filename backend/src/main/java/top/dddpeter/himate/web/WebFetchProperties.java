package top.dddpeter.himate.web;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 网页抓取配置（PLAN-WEB-TOOLS，{@code agent.web.fetch.*}）。
 *
 * <p>{@link #enabled} / {@link #jinaEnabled} 是首次默认值，运行时值以 SQLite
 * {@code app_config} 为准（{@link WebFetchSettings}，管理界面改完下一轮对话即生效）；
 * 其余为硬约束（超时、截断、预算），仅 yml/env 可调。
 */
@Component
@ConfigurationProperties(prefix = "agent.web.fetch")
public class WebFetchProperties {

    /** 总闸首次默认值：true（出网抓网页与联网搜索同级，不属高危面）。 */
    private boolean enabled = true;
    /** Jina Reader 降级首次默认值：直抓正文不足时调 r.jina.ai（URL 会发送给该第三方）。 */
    private boolean jinaEnabled = true;
    /** 单次返回给模型的最大字符数（超出截断）。 */
    private int maxContentLength = 100_000;
    /** 单次 HTTP 请求超时秒数。 */
    private int timeoutSeconds = 20;
    /** 每会话抓取调用硬预算（防 LLM 循环抓取，超过后工具返回收敛提示）。 */
    private int maxFetches = 12;
    /** 响应体字节上限（防超大响应占满内存）。 */
    private long maxBodyBytes = 5L * 1024 * 1024;
    /** Jina Reader 基地址（默认官方；单测注入本地 HttpServer 地址走全链路）。 */
    private String jinaBaseUrl = "https://r.jina.ai";
    /** 额外拒绝的 host 后缀（黑名单扩展位，暂未接线）。 */
    private List<String> blockedHosts = new ArrayList<>();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isJinaEnabled() {
        return jinaEnabled;
    }

    public void setJinaEnabled(boolean jinaEnabled) {
        this.jinaEnabled = jinaEnabled;
    }

    public int getMaxContentLength() {
        return maxContentLength;
    }

    public void setMaxContentLength(int maxContentLength) {
        this.maxContentLength = maxContentLength;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(int timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public int getMaxFetches() {
        return maxFetches;
    }

    public void setMaxFetches(int maxFetches) {
        this.maxFetches = maxFetches;
    }

    public long getMaxBodyBytes() {
        return maxBodyBytes;
    }

    public void setMaxBodyBytes(long maxBodyBytes) {
        this.maxBodyBytes = maxBodyBytes;
    }

    public String getJinaBaseUrl() {
        return jinaBaseUrl;
    }

    public void setJinaBaseUrl(String jinaBaseUrl) {
        this.jinaBaseUrl = jinaBaseUrl == null ? "" : jinaBaseUrl.replaceAll("/+$", "");
    }

    public List<String> getBlockedHosts() {
        return blockedHosts;
    }

    public void setBlockedHosts(List<String> blockedHosts) {
        this.blockedHosts = blockedHosts;
    }
}
