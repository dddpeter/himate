package top.dddpeter.himate.coupon;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 美团领券场景的配置（PLAN-MEITUAN-COUPON v1.4：Java 原生执行引擎）。
 *
 * <p>yml 只提供首次默认值；用户在场景中心改过的项以 SQLite（{@code app_config}）为准，
 * 见 {@link CouponSettings}。总闸 {@link #enabled} 默认关闭。
 */
@Component
@ConfigurationProperties(prefix = "coupon")
public class CouponProperties {

    /** 总闸：false 时工具返回「功能未开启」引导文案（场景中心可开）。 */
    private boolean enabled = false;
    /** 渠道码（技能 config.json 的 subChannelCode，接口必填）。 */
    private String subChannelCode = "";
    /** 渠道追踪参数（技能 config.json 的 lch，拼在券跳转链接后）。 */
    private String lch = "";
    /** 美团接口基址（脚本 BASE_URL）。 */
    private String baseUrl = "https://peppermall.meituan.com";
    /** 单次 HTTP 超时秒数。 */
    private int timeoutSeconds = 20;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getSubChannelCode() {
        return subChannelCode;
    }

    public void setSubChannelCode(String subChannelCode) {
        this.subChannelCode = subChannelCode;
    }

    public String getLch() {
        return lch;
    }

    public void setLch(String lch) {
        this.lch = lch;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(int timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }
}
