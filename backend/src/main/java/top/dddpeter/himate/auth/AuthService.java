package top.dddpeter.himate.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;

import top.dddpeter.himate.db.AuthCredentialStore;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 登录授权业务（PLAN-AUTH）：密码即身份的单用户模型。
 *
 * <p>职责：初始化（首次设密码）、登录（BCrypt 校验 + JWT 签发）、改密码
 * （token_version+1 全体下线）、同来源登录失败限速（连错 5 次指数退避）。
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    /** 密码最短长度（仅此一条规则：内网单用户场景，长度是第一杠杆）。 */
    public static final int MIN_PASSWORD_LENGTH = 8;
    /** 登录失败免罚次数；超过后进入指数退避（30s 起步翻倍，上限 30 分钟）。 */
    static final int MAX_FREE_ATTEMPTS = 5;
    static final long BACKOFF_BASE_SECONDS = 30;
    static final long BACKOFF_CAP_SECONDS = 30 * 60;

    private final AuthCredentialStore store;
    private final JwtService jwt;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();

    /** 来源 -> 失败状态（计数 + 退避截止时间戳）。 */
    private final Map<String, FailureState> failures = new ConcurrentHashMap<>();

    public AuthService(AuthCredentialStore store, JwtService jwt) {
        this.store = store;
        this.jwt = jwt;
    }

    // ==================== 状态 ====================

    public boolean isInitialized() {
        return store.isInitialized();
    }

    // ==================== 初始化 ====================

    /**
     * 首次设置密码。返回 LoginResult：ok 携带 token；
     * 已初始化 / 密码不合规返回 fail（error 文案区分两种情形）。
     */
    public synchronized LoginResult setup(String password) {
        if (isInitialized()) {
            return LoginResult.fail("密码已设置过，请直接登录或使用修改密码");
        }
        try {
            validate(password);
        } catch (IllegalArgumentException e) {
            return LoginResult.fail(e.getMessage());
        }
        store.insert(encoder.encode(password));
        cachedVersion = store.currentTokenVersion(); // 写路径同步缓存（否则未初始化期缓存的 0 会拒掉新 token）
        log.info("访问密码已设置（首次初始化）");
        return LoginResult.ok(jwt.issue(store.currentTokenVersion()), JwtService.TTL_SECONDS);
    }

    // ==================== 登录 ====================

    /**
     * 登录：密码正确且不在退避期则签发 token。
     * 返回 ok（含 token / expiresInSeconds）或 error 文案。
     */
    public LoginResult login(String source, String password) {
        FailureState st = failures.computeIfAbsent(source, k -> new FailureState());
        long wait = st.backoffRemainSeconds();
        if (wait > 0) {
            return LoginResult.fail("尝试过于频繁，请 " + wait + " 秒后重试");
        }
        if (password == null || password.isBlank()) {
            return LoginResult.fail("密码不能为空");
        }
        var row = store.load();
        boolean ok = row.isPresent()
                && encoder.matches(password, String.valueOf(row.get().get("password_hash")));
        if (!ok) {
            st.recordFailure();
            long penalty = st.backoffRemainSeconds();
            log.warn("登录失败: source={} 累计={}{}", source, st.count,
                    penalty > 0 ? " 进入退避 " + penalty + "s" : "");
            return LoginResult.fail(penalty > 0
                    ? "密码错误，连续失败较多，请 " + penalty + " 秒后重试"
                    : "密码错误");
        }
        // 评审 P1-4：成功即移除限速条目，避免无界增长（下次失败会重建）
        failures.remove(source);
        int ver = store.currentTokenVersion();
        String token = jwt.issue(ver);
        return LoginResult.ok(token, JwtService.TTL_SECONDS);
    }

    // ==================== 改密码 ====================

    /** 改密码：旧密码验证 + token_version+1（全部旧 token 失效）。 */
    public ChangeResult changePassword(String oldPassword, String newPassword) {
        var row = store.load();
        if (row.isEmpty()) {
            return ChangeResult.fail("尚未设置密码");
        }
        if (!encoder.matches(oldPassword == null ? "" : oldPassword,
                String.valueOf(row.get().get("password_hash")))) {
            return ChangeResult.fail("原密码错误");
        }
        try {
            validate(newPassword);
        } catch (IllegalArgumentException e) {
            return ChangeResult.fail(e.getMessage());
        }
        int newVer = store.updatePassword(encoder.encode(newPassword));
        cachedVersion = newVer; // 同进程缓存同步失效（verifyToken 不再读旧版本）
        log.info("访问密码已修改，token_version -> {}（全部旧 token 失效）", newVer);
        return ChangeResult.ok(newVer);
    }

    // ==================== Filter 用的 token 校验 ====================

    /** token_version 内存缓存（P3-2：聊天高频路径免查库；改密码时随库更新一并失效）。 */
    private volatile int cachedVersion = -1;

    /** 供 AuthFilter 调用：token 有效（签名/过期/ver 全对）返回 true。 */
    public boolean verifyToken(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        return jwt.verify(token, currentTokenVersionCached()).isPresent();
    }

    /** token_version：缓存优先，未命中查库并缓存（改密码路径主动刷新）。 */
    private int currentTokenVersionCached() {
        int v = cachedVersion;
        if (v >= 0) {
            return v;
        }
        v = store.currentTokenVersion();
        cachedVersion = v;
        return v;
    }

    // ==================== 限速 ====================

    private static void validate(String password) {
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("密码长度至少 " + MIN_PASSWORD_LENGTH + " 位");
        }
    }

    /** 单来源失败状态：连续失败计数与退避截止时间。 */
    static final class FailureState {
        private int count;
        private long backoffUntilEpochMs;

        synchronized long backoffRemainSeconds() {
            long remain = (backoffUntilEpochMs - System.currentTimeMillis()) / 1000;
            return Math.max(0, remain);
        }

        synchronized void recordFailure() {
            count++;
            if (count >= MAX_FREE_ATTEMPTS) {
                long penalty = Math.min(BACKOFF_CAP_SECONDS,
                        BACKOFF_BASE_SECONDS << Math.min(count - MAX_FREE_ATTEMPTS, 10));
                backoffUntilEpochMs = System.currentTimeMillis() + penalty * 1000;
            }
        }

        synchronized void reset() {
            count = 0;
            backoffUntilEpochMs = 0;
        }
    }

    // ==================== 结果载体 ====================

    public record LoginResult(boolean ok, String token, Long expiresInSeconds, String error) {
        static LoginResult ok(String token, long exp) {
            return new LoginResult(true, token, exp, null);
        }

        static LoginResult fail(String error) {
            return new LoginResult(false, null, null, error);
        }
    }

    public record ChangeResult(boolean ok, int tokenVersion, String error) {
        static ChangeResult ok(int ver) {
            return new ChangeResult(true, ver, null);
        }

        static ChangeResult fail(String error) {
            return new ChangeResult(false, 0, error);
        }
    }
}
