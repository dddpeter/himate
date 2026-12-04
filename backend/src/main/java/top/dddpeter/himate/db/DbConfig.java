package top.dddpeter.himate.db;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.util.Properties;

/**
 * SQLite 数据源与建库初始化。
 *
 * <p>库文件默认位于用户目录 {@code ~/.himate/db/himate.db}（{@code himate.db.path} 可覆盖）。
 * 运行时目录与库文件不存在则自动创建；三张表（sessions/messages/app_config）用
 * CREATE TABLE IF NOT EXISTS 幂等建表。开启 WAL + busy_timeout 以支撑多线程读写。
 */
@Configuration
public class DbConfig {

    private static final Logger log = LoggerFactory.getLogger(DbConfig.class);

    /** 显式暴露 DataSource Bean（否则 DataSourceAutoConfiguration 会尝试建 Hikari 池并因缺配置失败）。 */
    @Bean
    public org.springframework.jdbc.datasource.SimpleDriverDataSource appDataSource(
            @Value("${himate.db.path:}") String dbPath) throws Exception {
        Path file = resolveDbFile(dbPath);
        Files.createDirectories(file.getParent());

        var dataSource = new SimpleDriverDataSource();
        dataSource.setDriverClass(Class.forName("org.sqlite.JDBC").asSubclass(Driver.class));
        dataSource.setUrl("jdbc:sqlite:" + file.toAbsolutePath());
        Properties props = new Properties();
        props.setProperty("busy_timeout", "5000");
        dataSource.setConnectionProperties(props);
        return dataSource;
    }

    @Bean
    public JdbcTemplate appJdbcTemplate(org.springframework.jdbc.datasource.SimpleDriverDataSource appDataSource) {
        JdbcTemplate jdbc = new JdbcTemplate(appDataSource);
        initSchema(jdbc);
        log.info("SQLite 就绪: {}（sessions/messages/app_config）", appDataSource.getUrl());
        return jdbc;
    }

    /** 解析库文件路径：默认 ~/.himate/db/himate.db；支持 ~ 前缀。 */
    private static Path resolveDbFile(String dbPath) {
        String raw = (dbPath == null || dbPath.isBlank())
                ? "~/.himate/db/himate.db" : dbPath.trim();
        String home = System.getProperty("user.home");
        String expanded = raw.startsWith("~") ? home + raw.substring(1) : raw;
        Path p = Path.of(expanded);
        return Files.isDirectory(p) ? p.resolve("himate.db") : p;
    }

    /** 幂等建表（独立出来便于单测复用）。 */
    public static void initSchema(JdbcTemplate jdbc) {
        jdbc.execute("PRAGMA journal_mode=WAL");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS sessions (
                    id         TEXT PRIMARY KEY,
                    title      TEXT NOT NULL DEFAULT '新会话',
                    created_at INTEGER NOT NULL DEFAULT 0,
                    updated_at INTEGER NOT NULL DEFAULT 0
                )""");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS messages (
                    session_id TEXT    NOT NULL,
                    id         TEXT    NOT NULL,
                    payload    TEXT    NOT NULL,
                    timestamp  INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (session_id, id)
                )""");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_messages_session ON messages(session_id, timestamp)");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS app_config (
                    key        TEXT PRIMARY KEY,
                    value      TEXT NOT NULL,
                    updated_at INTEGER NOT NULL DEFAULT 0
                )""");
    }
}
