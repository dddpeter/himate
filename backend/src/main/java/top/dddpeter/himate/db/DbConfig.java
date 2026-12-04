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
        log.info("SQLite 就绪: {}（sessions/messages/app_config/model_providers/shell_history）", appDataSource.getUrl());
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
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS model_providers (
                    id          TEXT PRIMARY KEY,
                    name        TEXT NOT NULL,
                    protocol    TEXT NOT NULL,
                    base_url    TEXT,
                    api_key     TEXT,
                    model       TEXT,
                    max_tokens  INTEGER,
                    streaming   INTEGER NOT NULL DEFAULT 1,
                    reasoning   INTEGER NOT NULL DEFAULT 0,
                    vision      INTEGER,          -- NULL=未标注（按支持处理）
                    enabled     INTEGER NOT NULL DEFAULT 1,  -- 0=关闭：不进选择器、不参与默认回退
                    context_window INTEGER,
                    created_at  INTEGER NOT NULL DEFAULT 0,
                    updated_at  INTEGER NOT NULL DEFAULT 0
                )""");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS shell_history (
                    id          INTEGER PRIMARY KEY AUTOINCREMENT,
                    command     TEXT    NOT NULL,
                    mode        TEXT    NOT NULL,
                    exit_code   INTEGER NOT NULL DEFAULT 0,
                    duration_ms INTEGER NOT NULL DEFAULT 0,
                    truncated   INTEGER NOT NULL DEFAULT 0,
                    summary     TEXT,
                    created_at  INTEGER NOT NULL DEFAULT 0
                )""");
        jdbc.execute("CREATE INDEX IF NOT EXISTS idx_shell_history_created ON shell_history(created_at)");
        // 旧表补列（已有库升级：ADD COLUMN 对已存在的列报错，忽略即可）
        try {
            jdbc.execute("ALTER TABLE model_providers ADD COLUMN streaming INTEGER NOT NULL DEFAULT 1");
        } catch (Exception ignored) { }
        try {
            jdbc.execute("ALTER TABLE model_providers ADD COLUMN reasoning INTEGER NOT NULL DEFAULT 0");
        } catch (Exception ignored) { }
        try {
            jdbc.execute("ALTER TABLE model_providers ADD COLUMN context_window INTEGER");
        } catch (Exception ignored) { }
        try {
            jdbc.execute("ALTER TABLE model_providers ADD COLUMN vision INTEGER");
        } catch (Exception ignored) { }
        try {
            jdbc.execute("ALTER TABLE model_providers ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1");
        } catch (Exception ignored) { }
        // 一次性迁移：上一版把 vision 建成 NOT NULL DEFAULT 0，导致存量档案全被当成「不支持」。
        // 这里把历史默认值归为 NULL（未标注 = 支持），用户后续显式勾选的值不受影响。
        try {
            Integer migrated = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM app_config WHERE key = 'schema.vision_default_v1'", Integer.class);
            if (migrated == null || migrated == 0) {
                jdbc.update("UPDATE model_providers SET vision = NULL WHERE vision = 0");
                jdbc.update("""
                        INSERT OR REPLACE INTO app_config (key, value, updated_at) VALUES (?, ?, ?)""",
                        "schema.vision_default_v1", "1", System.currentTimeMillis());
            }
        } catch (Exception ignored) { }
        // 旧版 JSON 数组存 app_config(model_profiles) 的迁移：一条档案一行
        migrateModelProfilesJson(jdbc);
    }

    /** 把 app_config.model_profiles（JSON 数组）迁入 model_providers 表（幂等，迁完删除 KV）。 */
    private static void migrateModelProfilesJson(JdbcTemplate jdbc) {
        var rows = jdbc.queryForList("SELECT value FROM app_config WHERE key = 'model_profiles'");
        if (rows.isEmpty()) {
            return;
        }
        String raw = String.valueOf(rows.get(0).get("value"));
        try {
            com.fasterxml.jackson.databind.JsonNode arr =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(raw);
            long now = System.currentTimeMillis();
            if (arr.isArray()) {
                for (com.fasterxml.jackson.databind.JsonNode n : arr) {
                    String id = text(n, "id");
                    if (id == null || jdbc.queryForObject(
                            "SELECT COUNT(*) FROM model_providers WHERE id = ?", Integer.class, id) > 0) {
                        continue;
                    }
                    jdbc.update("""
                            INSERT INTO model_providers (id, name, protocol, base_url, api_key, model, max_tokens, created_at, updated_at)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                            id,
                            text(n, "name") == null ? id : text(n, "name"),
                            text(n, "protocol") == null ? "openai" : text(n, "protocol"),
                            text(n, "baseUrl"),
                            text(n, "apiKey"),
                            text(n, "model"),
                            n.hasNonNull("maxTokens") ? n.get("maxTokens").asInt() : null,
                            now, now);
                }
            }
            jdbc.update("DELETE FROM app_config WHERE key = 'model_profiles'");
            log.info("model_profiles JSON → model_providers 表迁移完成");
        } catch (Exception e) {
            log.warn("model_profiles JSON 迁移失败（保留原 KV，不影响启动）: {}", e.getMessage());
        }
    }

    private static String text(com.fasterxml.jackson.databind.JsonNode node, String field) {
        return node.hasNonNull(field) ? node.get(field).asText() : null;
    }
}
