package top.dddpeter.himate.coupon;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.SessionMetaStore;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 美团领券设置：总闸、技能目录、token 文件、脚本超时，全部存 SQLite {@code app_config}。
 *
 * <p>yml（{@code coupon.*}）只作为**首次默认值**；一旦场景中心写过就以库里的为准。
 * 所有读取都取当前值（volatile 字段），开关改动下一轮对话即生效，无需重建 assistant
 * （与 {@link top.dddpeter.himate.tools.ShellSettings} 同一套机制）。
 *
 * <p>token 安全：auth-file 只是路径配置；user_token 本体永远只存在该文件里
 * （技能 Critical Rule #9/#10），本类不读不缓存 token 内容。
 */
@Component
public class CouponSettings {

    private static final Logger log = LoggerFactory.getLogger(CouponSettings.class);

    public static final String KEY_ENABLED = "coupon.enabled";
    public static final String KEY_SKILL_DIR = "coupon.skill-dir";
    public static final String KEY_AUTH_FILE = "coupon.auth-file";
    public static final String KEY_TIMEOUT = "coupon.script-timeout-seconds";
    public static final String KEY_PYTHON = "coupon.python";

    private final SessionMetaStore store;

    private volatile boolean enabled;
    private volatile String skillDir;
    private volatile String authFile;
    private volatile int timeoutSeconds;
    private volatile String python;

    public CouponSettings(SessionMetaStore store, CouponProperties properties) {
        this.store = store;
        this.enabled = Boolean.parseBoolean(readStored(KEY_ENABLED, String.valueOf(properties.isEnabled())));
        this.skillDir = readStored(KEY_SKILL_DIR, properties.getSkillDir());
        this.authFile = readStored(KEY_AUTH_FILE, properties.getAuthFile());
        this.timeoutSeconds = clampTimeout(readStored(KEY_TIMEOUT, String.valueOf(properties.getScriptTimeoutSeconds())));
        this.python = readStored(KEY_PYTHON, properties.getPython());
        log.info("领券设置: enabled={} skillDir={} authFile={} timeout={}s python={}",
                enabled, skillDir, authFile, timeoutSeconds, python);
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

    // ==================== 路径与执行参数 ====================

    /** 技能目录（已展开 ~ 的绝对路径；可能尚不存在——骨架期脚本未迁移）。 */
    public Path skillDir() {
        return expand(skillDir);
    }

    /** token 文件路径（只存路径，不读内容）。 */
    public Path authFile() {
        return expand(authFile);
    }

    /** 脚本执行超时秒数（钳制 5~120）。 */
    public int timeoutSeconds() {
        return timeoutSeconds;
    }

    /** python 解释器命令。 */
    public String python() {
        return python;
    }

    /** 修改技能目录并持久化（支持 ~ 前缀）。 */
    public String setSkillDir(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("技能目录不能为空");
        }
        this.skillDir = raw.trim();
        persist(KEY_SKILL_DIR, this.skillDir);
        return skillDir().toString();
    }

    /** 修改 token 文件路径并持久化（支持 ~ 前缀）。 */
    public String setAuthFile(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("token 文件路径不能为空");
        }
        this.authFile = raw.trim();
        persist(KEY_AUTH_FILE, this.authFile);
        return authFile().toString();
    }

    /** 修改脚本超时秒数并持久化（钳制 5~120）。 */
    public int setTimeoutSeconds(int next) {
        this.timeoutSeconds = clampTimeout(String.valueOf(next));
        persist(KEY_TIMEOUT, String.valueOf(this.timeoutSeconds));
        return this.timeoutSeconds;
    }

    /** 修改 python 命令并持久化。 */
    public String setPython(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("python 命令不能为空");
        }
        this.python = raw.trim();
        persist(KEY_PYTHON, this.python);
        return this.python;
    }

    // ==================== 内部 ====================

    private static int clampTimeout(String raw) {
        int v;
        try {
            v = Integer.parseInt(raw.trim());
        } catch (Exception e) {
            v = 30;
        }
        return Math.max(5, Math.min(120, v));
    }

    /** 展开 {@code ~} 并绝对化归一化（不要求存在）。 */
    private static Path expand(String raw) {
        String home = System.getProperty("user.home");
        String s = raw.trim();
        if (s.equals("~")) {
            s = home;
        } else if (s.startsWith("~/") || s.startsWith("~\\")) {
            s = home + s.substring(1);
        }
        return Path.of(s).toAbsolutePath().normalize();
    }

    /** 本地凭证文件是否已存在（供状态/健康探针，不读内容）。 */
    public boolean authFileExists() {
        try {
            return Files.isRegularFile(authFile());
        } catch (Exception e) {
            return false;
        }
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
