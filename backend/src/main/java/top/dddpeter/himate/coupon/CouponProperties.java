package top.dddpeter.himate.coupon;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 美团领券场景的配置（PLAN-MEITUAN-COUPON）。
 *
 * <p>yml 只提供首次默认值；用户在场景中心改过的项以 SQLite（{@code app_config}）为准，
 * 见 {@link CouponSettings}。总闸 {@link #enabled} 默认关闭——骨架期脚本未到位，
 * 关闭时 CouponTools 对模型返回引导文案而不是执行。
 */
@Component
@ConfigurationProperties(prefix = "coupon")
public class CouponProperties {

    /** 总闸：false 时工具返回「功能未开启」引导文案（场景中心可开）。 */
    private boolean enabled = false;
    /** meituan-coupon 技能目录（含 auth.py / issue.py / query.py）。 */
    private String skillDir = "~/.agents/skills/meituan-coupon";
    /** 认证 token 文件（绑设备，只读本地原文件，不迁移不复制——技能 Critical Rule #9）。 */
    private String authFile = "~/.xiaomei-workspace/skills_local_cache/.shared/mt_auth_tokens.json";
    /** 单次脚本执行超时秒数（超时杀进程）。 */
    private int scriptTimeoutSeconds = 30;
    /** python 解释器命令（Windows 通常是 python，Linux/macOS 可能是 python3）。 */
    private String python = "python";

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getSkillDir() {
        return skillDir;
    }

    public void setSkillDir(String skillDir) {
        this.skillDir = skillDir;
    }

    public String getAuthFile() {
        return authFile;
    }

    public void setAuthFile(String authFile) {
        this.authFile = authFile;
    }

    public int getScriptTimeoutSeconds() {
        return scriptTimeoutSeconds;
    }

    public void setScriptTimeoutSeconds(int scriptTimeoutSeconds) {
        this.scriptTimeoutSeconds = scriptTimeoutSeconds;
    }

    public String getPython() {
        return python;
    }

    public void setPython(String python) {
        this.python = python;
    }
}
