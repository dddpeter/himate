package top.dddpeter.himate.coupon;

import com.alibaba.fastjson2.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 美团领券本地认证存储（PLAN-MEITUAN-COUPON v1.4：Java 原生执行引擎的存储层）。
 *
 * <p>文件 {@code ~/.himate/coupon/auth.json}，字段与技能 auth 文件同语义：
 * {@code user_token / device_token / phone_masked / terms_accepted / authed_at}。
 *
 * <p>红线落地：
 * <ul>
 *   <li>Critical Rule #9：敏感信息仅写本地文件，不上传；</li>
 *   <li>Critical Rule #10：任何日志不得输出完整 token——本类只在 debug 级打印字段存在性；</li>
 *   <li>device_token 语义对齐 auth.py：send-sms 时生成并持久化，此后永不覆盖
 *       （服务端把 token 绑定到该设备号）；logout 仅清 user_token。</li>
 * </ul>
 */
@Component
public class CouponAuthStore {

    private static final Logger log = LoggerFactory.getLogger(CouponAuthStore.class);

    private final Path file;

    @org.springframework.beans.factory.annotation.Autowired
    public CouponAuthStore(org.springframework.core.env.Environment env) {
        String raw = env.getProperty("coupon.auth-store", "");
        this.file = raw.isBlank()
                ? Path.of(System.getProperty("user.home"), ".himate", "coupon", "auth.json")
                : Path.of(expandHome(raw));
    }

    /** 单测注入自定义路径。 */
    CouponAuthStore(Path file) {
        this.file = file;
    }

    // ==================== 读 ====================

    public synchronized String userToken() {
        return data().getString("user_token");
    }

    /** 是否存在本地 token（状态面板/健康探针用，不校验有效性）。 */
    public synchronized boolean hasToken() {
        String t = userToken();
        return t != null && !t.isBlank();
    }

    /** 已持久化的 device_token（可能为空——首次 send-sms 时生成）。 */
    public synchronized String deviceToken() {
        return textOr(data().getString("device_token"), "");
    }

    public synchronized String phoneMasked() {
        return textOr(data().getString("phone_masked"), "");
    }

    public synchronized boolean termsAccepted() {
        return data().getBooleanValue("terms_accepted");
    }

    // ==================== 写 ====================

    /** 用户同意协议（本地持久化，跨会话有效）。 */
    public synchronized void setTermsAccepted(boolean accepted) {
        JSONObject d = data();
        d.put("terms_accepted", accepted);
        save(d);
    }

    /** 发送验证码前锁定设备号：已有则复用；没有则用手机号生成并持久化（auth.py 同语义）。 */
    public synchronized String ensureDeviceToken(String seed) {
        JSONObject d = data();
        String existing = textOr(d.getString("device_token"), "");
        if (!existing.isBlank()) {
            return existing;
        }
        String generated = md5(seed + System.currentTimeMillis() + ThreadLocalRandom.current().nextInt(1000));
        d.put("device_token", generated);
        if (d.getString("phone_masked") == null) {
            d.put("phone_masked", mask(seed));
        }
        save(d);
        return generated;
    }

    /** 登录成功：写入 token 与脱敏手机号（合并更新，保留 terms_accepted 等字段——auth.py 同语义）。 */
    public synchronized void saveLogin(String userToken, String phoneMasked, String deviceToken) {
        JSONObject d = data();
        d.put("user_token", userToken);
        d.put("phone_masked", phoneMasked);
        d.put("device_token", deviceToken);
        d.put("authed_at", System.currentTimeMillis() / 1000);
        save(d);
    }

    /** 退出登录：仅清 user_token，device_token 保留（auth.py logout 语义）。 */
    public synchronized void logout() {
        JSONObject d = data();
        d.put("user_token", "");
        save(d);
    }

    // ==================== 内部 ====================

    private JSONObject data() {
        try {
            if (Files.isRegularFile(file)) {
                JSONObject o = JSONObject.parseObject(Files.readString(file, StandardCharsets.UTF_8));
                if (o != null) {
                    return o;
                }
                // 文件存在但解析为空（空内容/字面 null）：同样不能当空对象继续写，先保留现场
                throw new IllegalStateException("auth.json 内容为空或已损坏");
            }
        } catch (Exception e) {
            log.warn("领券认证存储读取失败，已备份损坏文件并按空处理: {}", e.getMessage());
            quarantine();
        }
        return new JSONObject();
    }

    /**
     * 解析失败时把原文件改名为 {@code auth.json.corrupt-<时间戳>} 保留现场，
     * 避免下一次 save（登录/同意协议）用新对象把唯一 token 副本静默覆盖。
     */
    private void quarantine() {
        Path backup = file.resolveSibling(file.getFileName() + ".corrupt-" + System.currentTimeMillis());
        try {
            Files.move(file, backup, StandardCopyOption.REPLACE_EXISTING);
            log.warn("领券认证文件已备份: {} → {}", file, backup);
        } catch (Exception e) {
            log.error("领券认证文件备份失败（原文件保留）: {}", e.getMessage());
        }
    }

    private void save(JSONObject data) {
        try {
            Files.createDirectories(file.getParent());
            // 先写临时文件再原子替换，避免写一半损坏 token（Windows 原子替换可用 ATOMIC_MOVE）
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, data.toJSONString(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception atomicUnsupported) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception e) {
            log.warn("领券认证存储写入失败: {}", e.getMessage());
        }
    }

    /** MD5 hex（auth.py generate_device_token / issue.py gen_redeem_code 同算法）。 */
    static String md5(String raw) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("MD5 不可用", e);
        }
    }

    /** 手机号脱敏：138****5678（非 11 位返回空）。 */
    static String mask(String phone) {
        if (phone == null || phone.length() != 11) {
            return "";
        }
        return phone.substring(0, 3) + "****" + phone.substring(7);
    }

    private static String expandHome(String raw) {
        String home = System.getProperty("user.home");
        String s = raw.trim();
        if (s.startsWith("~/") || s.startsWith("~\\")) {
            s = home + s.substring(1);
        }
        return s;
    }

    private static String textOr(String v, String fallback) {
        return v == null || v.isBlank() ? fallback : v;
    }
}
