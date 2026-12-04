package top.dddpeter.himate.coupon;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.SessionMetaStore;

/**
 * 美团领券设置（PLAN-MEITUAN-COUPON v1.4：Java 原生执行引擎）：总闸、渠道码、接口基址、HTTP 超时。
 *
 * <p>yml（{@code coupon.*}）只作为**首次默认值**；一旦场景中心写过就以 SQLite {@code app_config} 为准。
 * 所有读取取当前值（volatile 字段），开关改动下一轮对话即生效，无需重建 assistant
 * （与 {@link top.dddpeter.himate.tools.ShellSettings} 同一套机制）。
 *
 * <p>认证存储不在本类管理——token 本体在 {@link CouponAuthStore}（~/.himate/coupon/auth.json），
 * 这里只存非敏感配置。
 */
@Component
public class CouponSettings {

    private static final Logger log = LoggerFactory.getLogger(CouponSettings.class);

    public static final String KEY_ENABLED = "coupon.enabled";
    public static final String KEY_SUB_CHANNEL = "coupon.sub-channel-code";
    public static final String KEY_LCH = "coupon.lch";
    public static final String KEY_BASE_URL = "coupon.base-url";
    public static final String KEY_TIMEOUT = "coupon.timeout-seconds";

    private final SessionMetaStore store;

    private volatile boolean enabled;
    private volatile String subChannelCode;
    private volatile String lch;
    private volatile String baseUrl;
    private volatile int timeoutSeconds;

    public CouponSettings(SessionMetaStore store, CouponProperties properties) {
        this.store = store;
        this.enabled = Boolean.parseBoolean(readStored(KEY_ENABLED, String.valueOf(properties.isEnabled())));
        this.subChannelCode = readStored(KEY_SUB_CHANNEL, properties.getSubChannelCode());
        this.lch = readStored(KEY_LCH, properties.getLch());
        this.baseUrl = readStored(KEY_BASE_URL, properties.getBaseUrl());
        this.timeoutSeconds = clampTimeout(readStored(KEY_TIMEOUT, String.valueOf(properties.getTimeoutSeconds())));
        log.info("领券设置: enabled={} baseUrl={} timeout={}s subChannelCode={}",
                enabled, baseUrl, timeoutSeconds, subChannelCode.isBlank() ? "（未配置）" : "已配置");
    }

    // ==================== 总闸 ====================

    /** 总闸：关闭时 CouponTools 返回引导文案（模型侧始终可见工具，内部拦）。 */
    public boolean enabled() {
        return enabled;
    }

    /** 开关总闸并持久化（即时生效）。 */
    public boolean setEnabled(boolean next) {
        this.enabled = next;
        persist(KEY_ENABLED, String.valueOf(next));
        log.info("领券总闸切换为: {}", next);
        return next;
    }

    // ==================== 接口参数 ====================

    /** 渠道码（接口必填；技能 config.json 同值）。 */
    public String subChannelCode() {
        return subChannelCode == null ? "" : subChannelCode;
    }

    /** 渠道追踪参数（拼在券跳转链接后）。 */
    public String lch() {
        return lch == null ? "" : lch;
    }

    /** 接口基址。 */
    public String baseUrl() {
        return baseUrl;
    }

    /** HTTP 超时秒数（钳制 5~120）。 */
    public int timeoutSeconds() {
        return timeoutSeconds;
    }

    /** 修改渠道码并持久化。 */
    public String setSubChannelCode(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("渠道码不能为空");
        }
        this.subChannelCode = raw.trim();
        persist(KEY_SUB_CHANNEL, this.subChannelCode);
        return this.subChannelCode;
    }

    /** 修改 HTTP 超时秒数并持久化（钳制 5~120）。 */
    public int setTimeoutSeconds(int next) {
        this.timeoutSeconds = clampTimeout(String.valueOf(next));
        persist(KEY_TIMEOUT, String.valueOf(this.timeoutSeconds));
        return this.timeoutSeconds;
    }

    // ==================== 内部 ====================

    private static int clampTimeout(String raw) {
        int v;
        try {
            v = Integer.parseInt(raw.trim());
        } catch (Exception e) {
            v = 20;
        }
        return Math.max(5, Math.min(120, v));
    }

    private void persist(String key, String value) {
        try {
            store.putConfig(key, value);
        } catch (Exception e) {
            log.warn("领券设置保存失败: key={} error={}", key, e.getMessage());
        }
    }

    private String readStored(String key, String fallback) {
        try {
            String v = store.getConfig(key);
            return v == null || v.isBlank() ? fallback : v;
        } catch (Exception e) {
            return fallback;
        }
    }
}
