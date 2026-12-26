package top.dddpeter.himate.tools;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 本地命令执行的配置（PLAN-V3 R5）。
 *
 * <p>三层安全门的第一层：{@link #allowed} 总闸（默认 false，工具对模型不可见）。
 * 其余为硬约束：超时钳制、输出截断、工作目录锁死。
 */
@Component
@ConfigurationProperties(prefix = "agent.shell")
public class ShellProperties {

    /** 总闸：false 时 ShellTools 不注册，模型看不到该工具。 */
    private boolean allowed = false;
    /** 运行模式：off / auto（可在管理界面切换，存 SQLite；模式层已下线 confirm 模式，判定层确认链路仍在）。 */
    private String mode = "auto";
    /** Windows shell 选择：auto / bash / powershell / cmd / 自定义可执行文件路径（存 SQLite，非 Windows 恒用 sh）。 */
    private String shell = "auto";
    /** 工作目录（默认直接用 storage.local-path）。 */
    private String cwd = "";
    /** 单次执行最长秒数（硬上限，请求参数不能突破）。 */
    private int maxTimeoutSeconds = 120;
    /** confirm 等待用户确认的最长秒数，超时自动拒绝（判定层 GUARDED 档与敏感写入弹卡共用）。 */
    private int confirmTimeoutSeconds = 120;
    /** stdout/stderr 各自截断字节数。 */
    private int maxOutputBytes = 8192;
    /** 额外黑名单正则（在内置规则之外追加）。 */
    private List<String> blockedPatterns = new ArrayList<>();
    /** 自定义硬拒正则：命中即 FATAL，不提供放行通道；也是 FATAL 分支的唯一无害验证手段。 */
    private List<String> fatalPatterns = new ArrayList<>();
    /** FATAL 硬拒开关：置 false 时 FATAL 退回弹卡，只给调试 / 排障用（注意会重新打开子代理对 FATAL 的自动放行通道）。 */
    private boolean fatalHardBlock = true;
    /** 输出解码编码：auto（默认，按字节自动检测 UTF-8/GBK，吸收自 agentscope coding 包）/ UTF-8 / GBK 等 charset 名。 */
    private String encoding = "auto";
    /** shell 历史环形上限。 */
    private int historyLimit = 200;

    public boolean isAllowed() {
        return allowed;
    }

    public void setAllowed(boolean allowed) {
        this.allowed = allowed;
    }

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public String getShell() {
        return shell;
    }

    public void setShell(String shell) {
        this.shell = shell;
    }

    public String getCwd() {
        return cwd;
    }

    public void setCwd(String cwd) {
        this.cwd = cwd;
    }

    public int getMaxTimeoutSeconds() {
        return maxTimeoutSeconds;
    }

    public void setMaxTimeoutSeconds(int maxTimeoutSeconds) {
        this.maxTimeoutSeconds = maxTimeoutSeconds;
    }

    public int getConfirmTimeoutSeconds() {
        return confirmTimeoutSeconds;
    }

    public void setConfirmTimeoutSeconds(int confirmTimeoutSeconds) {
        this.confirmTimeoutSeconds = confirmTimeoutSeconds;
    }

    public int getMaxOutputBytes() {
        return maxOutputBytes;
    }

    public void setMaxOutputBytes(int maxOutputBytes) {
        this.maxOutputBytes = maxOutputBytes;
    }

    public List<String> getBlockedPatterns() {
        return blockedPatterns;
    }

    public void setBlockedPatterns(List<String> blockedPatterns) {
        this.blockedPatterns = blockedPatterns;
    }

    public List<String> getFatalPatterns() {
        return fatalPatterns;
    }

    public void setFatalPatterns(List<String> fatalPatterns) {
        this.fatalPatterns = fatalPatterns;
    }

    public boolean isFatalHardBlock() {
        return fatalHardBlock;
    }

    public void setFatalHardBlock(boolean fatalHardBlock) {
        this.fatalHardBlock = fatalHardBlock;
    }

    public String getEncoding() {
        return encoding;
    }

    public void setEncoding(String encoding) {
        this.encoding = encoding;
    }

    public int getHistoryLimit() {
        return historyLimit;
    }

    public void setHistoryLimit(int historyLimit) {
        this.historyLimit = historyLimit;
    }
}
