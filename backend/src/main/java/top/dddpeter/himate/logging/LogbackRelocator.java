package top.dddpeter.himate.logging;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * 运行期把 logback 的文件输出切到新目录（无需重启）。
 *
 * <p>只改 {@code logback-spring.xml} 里已声明的滚动文件 appender（按名字识别：
 * {@code FILE} → {@code himate.log}，{@code ERROR_FILE} → {@code himate-error.log}），
 * 控制台输出与其它 appender 不受影响。切换顺序：先 {@code stop()} 让旧文件落盘关闭，
 * 再改文件名与滚动模板，最后 {@code start()}。任一步异常都会把该 appender 恢复到原路径，
 * 保证「切换失败也不会没有日志」。
 */
@Component
public class LogbackRelocator {

    /** 主日志文件基名（不含扩展名）。 */
    public static final String APP_FILE_BASE = "himate";
    /** 错误日志文件基名。 */
    public static final String ERROR_FILE_BASE = "himate-error";

    /**
     * 把文件 appender 切到目标目录。
     *
     * @param dir 目标目录（调用方负责保证存在且可写）
     * @return 是否至少切换了一个 appender（无文件 appender 时返回 false，属正常情况）
     */
    public boolean relocate(Path dir) {
        Object factory = LoggerFactory.getILoggerFactory();
        if (!(factory instanceof LoggerContext context)) {
            return false;
        }
        return relocate(context, dir);
    }

    /** 指定 LoggerContext 重定向（包内可见：单测用独立 context，不碰全局日志）。 */
    boolean relocate(LoggerContext context, Path dir) {
        List<RollingFileAppender<ILoggingEvent>> appenders = fileAppenders(context);
        int changed = 0;
        for (RollingFileAppender<ILoggingEvent> appender : appenders) {
            String base = baseFor(appender);
            if (retarget(appender, dir, base)) {
                changed++;
            }
        }
        if (changed > 0) {
            context.getLogger(Logger.ROOT_LOGGER_NAME).info("日志输出目录已切换到: {}", dir);
        }
        return changed > 0;
    }

    /**
     * 判断 appender 对应哪个基名：优先看当前文件名提取（取末段「基名.log」，保住
     * {@code himate-dev} 等形态后缀），提取不出时按 appender 名字回退到生产基名。
     */
    static String baseFor(RollingFileAppender<ILoggingEvent> appender) {
        String file = currentFile(appender);
        if (file != null) {
            String name = file.replace('\\', '/');
            int slash = name.lastIndexOf('/');
            String fileName = slash >= 0 ? name.substring(slash + 1) : name;
            // 剥壳顺序先 .log.gz 后 .log：滚动边界的归档名是「基名.日期.i.log.gz」
            for (String ext : new String[]{".log.gz", ".log"}) {
                if (fileName.endsWith(ext) && fileName.length() > ext.length()) {
                    return fileName.substring(0, fileName.length() - ext.length());
                }
            }
        }
        return ERROR_FILE_BASE.equals(appender.getName()) ? ERROR_FILE_BASE : APP_FILE_BASE;
    }

    /** 读取 appender 当前文件名：无滚动策略时 {@code getFile()} 会 NPE，故兜底返回 null。 */
    static String currentFile(RollingFileAppender<ILoggingEvent> appender) {
        try {
            return appender.getFile();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static List<RollingFileAppender<ILoggingEvent>> fileAppenders(LoggerContext context) {
        List<RollingFileAppender<ILoggingEvent>> found = new ArrayList<>();
        Iterator<Appender<ILoggingEvent>> it = context.getLogger(Logger.ROOT_LOGGER_NAME).iteratorForAppenders();
        while (it.hasNext()) {
            if (it.next() instanceof RollingFileAppender<ILoggingEvent> rolling) {
                found.add(rolling);
            }
        }
        return found;
    }

    /** 切换单个 appender；失败则恢复原配置。 */
    private static boolean retarget(RollingFileAppender<ILoggingEvent> appender, Path dir, String base) {
        String oldFile = currentFile(appender);
        String dirText = dir.toString().replace('\\', '/');
        String newFile = dir.resolve(base + ".log").toString();
        String oldPattern = null;
        SizeAndTimeBasedRollingPolicy<?> policy = null;
        if (appender.getRollingPolicy() instanceof SizeAndTimeBasedRollingPolicy<?> p) {
            policy = p;
            oldPattern = p.getFileNamePattern();
        }
        try {
            appender.stop();
            appender.setFile(newFile);
            if (policy != null) {
                policy.stop();
                policy.setFileNamePattern(dirText + "/" + base + ".%d{yyyy-MM-dd}.%i.log");
                policy.start();
            }
            appender.start();
            return true;
        } catch (Exception e) {
            try {
                appender.stop();
                appender.setFile(oldFile);
                if (policy != null) {
                    policy.stop();
                    policy.setFileNamePattern(oldPattern);
                    policy.start();
                }
                appender.start();
            } catch (Exception ignored) {
                // 恢复也失败时只能保留当前状态，避免再次抛出掩盖原始错误
            }
            return false;
        }
    }
}
