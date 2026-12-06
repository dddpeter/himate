package top.dddpeter.himate.logging;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

import java.nio.file.Path;

/**
 * 把日志目录在「日志系统初始化之前」换算成绝对路径并写回环境。
 *
 * <p>时序要点：Spring Boot 在 {@code ApplicationEnvironmentPreparedEvent} 阶段先跑
 * {@link EnvironmentPostProcessor}，再初始化日志（LoggingApplicationListener 顺序更靠后），
 * 所以这里写入的值能被 {@code logback-spring.xml} 的 {@code <springProperty>} 读到。
 *
 * <p>不在这里创建目录：logback 的 FileAppender 会自动创建父目录，且此处失败不应阻断启动。
 */
public class LogDirEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String raw = environment.getProperty(LogPaths.PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = environment.getProperty(LogPaths.ENV);
        }
        Path dir = LogPaths.normalize(raw);
        String value = dir.toString();
        // 同时写系统属性：logback 若不走 springProperty 兜底也能取到
        System.setProperty(LogPaths.PROPERTY, value);
        environment.getSystemProperties().put(LogPaths.PROPERTY, value);
    }

    @Override
    public int getOrder() {
        // 必须早于 LoggingApplicationListener（HIGHEST_PRECEDENCE + 20）
        return Ordered.HIGHEST_PRECEDENCE + 5;
    }
}
