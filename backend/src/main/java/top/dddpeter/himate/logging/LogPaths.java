package top.dddpeter.himate.logging;

import java.nio.file.Path;

/**
 * 日志目录路径口径（唯一实现，供启动期 post-processor、运行期设置与界面展示共用）。
 *
 * <p>优先级：SQLite 内配置（管理界面保存过）&gt; 环境变量/配置项 {@code himate.log.dir}
 * （或 {@code HIMATE_LOG_DIR}）&gt; 默认 {@code ~/.himate/logs}。
 *
 * <p>支持 {@code ~} 与 {@code ~/xxx} 前缀（logback 自己不会展开 {@code ~}，所以统一在这里展开）。
 */
public final class LogPaths {

    /** 配置项名（application.yml / 系统属性）。 */
    public static final String PROPERTY = "himate.log.dir";
    /** 环境变量名（与配置项等价，便于容器部署）。 */
    public static final String ENV = "HIMATE_LOG_DIR";

    private LogPaths() {
    }

    /** 默认日志目录：{@code ~/.himate/logs}。 */
    public static Path defaultDir() {
        return Path.of(System.getProperty("user.home"), ".himate", "logs");
    }

    /**
     * 把用户输入的路径展开为绝对路径；空值表示使用默认目录。
     *
     * @param raw 原始路径（可能带 {@code ~} 或为空白）
     */
    public static Path expand(String raw) {
        String home = System.getProperty("user.home");
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            return defaultDir();
        }
        if (value.equals("~")) {
            return Path.of(home);
        }
        if (value.startsWith("~/") || value.startsWith("~\\")) {
            return Path.of(home, value.substring(2));
        }
        return Path.of(value);
    }

    /** 展开并归一化为绝对路径（展示与比较用）。 */
    public static Path normalize(String raw) {
        return expand(raw).toAbsolutePath().normalize();
    }
}
