package top.dddpeter.himate.coupon;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 美团领券管理端点（PLAN-MEITUAN-COUPON M5）：
 * 场景中心的状态总览 / 近 15 天记录 / 总闸开关。
 *
 * <p>认证不做独立 REST 端点——登录走聊天流（Critical Rule #12 登录只能用户主动发起，
 * 聊天是唯一入口）；status 里的认证态取自内存状态机 + token 文件存在性，
 * 不做网络校验（token-verify 是脚本网络调用，不该挂在轮询端点上）。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class CouponController {

    private static final Logger log = LoggerFactory.getLogger(CouponController.class);

    private final CouponSettings settings;
    private final CouponAuthService auth;
    private final CouponAuthStore store;
    private final CouponRecordStore records;

    public CouponController(CouponSettings settings, CouponAuthService auth,
                            CouponAuthStore store, CouponRecordStore records) {
        this.settings = settings;
        this.auth = auth;
        this.store = store;
        this.records = records;
    }

    /** 领券状态总览（场景中心面板数据源）。 */
    @GetMapping("/coupon/status")
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", settings.enabled());
        m.put("authState", auth.state().name());
        m.put("tokenFileExists", store.hasToken());
        m.put("phoneMasked", store.phoneMasked());
        m.put("termsAccepted", store.termsAccepted());
        m.put("todayClaimed", records.hasTodaySuccess());
        m.put("pendingPhoneMasked", auth.pendingPhoneMasked());
        if (auth.state() == CouponAuthService.State.VERIFY_REQUIRED) {
            m.put("redirectUrl", auth.redirectUrl());
        }
        m.put("lastCode", auth.lastCode());
        return m;
    }

    /** 近 N 天领券记录（默认 15 天，倒序）。 */
    @GetMapping("/coupon/records")
    public Map<String, Object> records(@RequestParam(defaultValue = "15") int days) {
        List<Map<String, Object>> items = records.recentDays(days);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", items);
        m.put("days", Math.max(1, Math.min(90, days)));
        return m;
    }

    /** 开关总闸（即时生效，存 SQLite，无需重建 assistant）。 */
    @PutMapping("/coupon/enabled")
    public Map<String, Object> setEnabled(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("enabled");
        if (raw == null) {
            return Map.of("ok", false, "error", "缺少 enabled 参数");
        }
        boolean next = Boolean.parseBoolean(String.valueOf(raw));
        settings.setEnabled(next);
        log.info("领券总闸经场景中心切换: enabled={}", next);
        return Map.of("ok", true, "enabled", next);
    }
}
