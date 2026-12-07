package top.dddpeter.himate.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 评审 S3：vision 列规范化触发表重建时，key_id/secret_key（hqai 凭证列）必须保留。 */
class DbConfigVisionRebuildTest {

    @TempDir
    Path tmp;

    @Test
    void vision重建保留凭证列() {
        var ds = new SimpleDriverDataSource(new org.sqlite.JDBC(),
                "jdbc:sqlite:" + tmp.resolve("t.db"));
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        // 旧 schema：vision NOT NULL（触发重建条件），且已带 hqai 凭证两列与时间戳列
        // （复审红1：缺 created_at/updated_at 会让重建 INSERT 报 no such column 被吞掉，
        // 断言落在未重建的原表上假通过）
        jdbc.execute("""
                CREATE TABLE model_providers (
                    id TEXT PRIMARY KEY, name TEXT NOT NULL, protocol TEXT NOT NULL,
                    base_url TEXT, api_key TEXT, key_id TEXT, secret_key TEXT,
                    model TEXT, max_tokens INTEGER, streaming INTEGER NOT NULL DEFAULT 1,
                    reasoning INTEGER NOT NULL DEFAULT 0, vision INTEGER NOT NULL,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    created_at INTEGER NOT NULL DEFAULT 0, updated_at INTEGER NOT NULL DEFAULT 0
                )""");
        jdbc.update("INSERT INTO model_providers (id, name, protocol, api_key, key_id, secret_key, vision) "
                + "VALUES ('p1', 'HQAI', 'openai', 'sk-old', 'kid1', 'sec1', 0)");
        jdbc.update("INSERT INTO model_providers (id, name, protocol, api_key, key_id, secret_key, vision) "
                + "VALUES ('p2', 'V', 'openai', 'sk-v', 'kid2', 'sec2', 1)");

        DbConfig.initSchema(jdbc);

        var row = jdbc.queryForMap(
                "SELECT key_id, secret_key, vision FROM model_providers WHERE id = 'p1'");
        assertEquals("kid1", row.get("key_id"), "重建后 key_id 必须保留");
        assertEquals("sec1", row.get("secret_key"), "重建后 secret_key 必须保留");
        // 0→NULL 是 normalizeVisionColumn 的预期映射（历史 0 归为未标注）
        org.junit.jupiter.api.Assertions.assertNull(row.get("vision"), "vision=0 应映射为 NULL");
        var row2 = jdbc.queryForMap(
                "SELECT key_id, secret_key, vision FROM model_providers WHERE id = 'p2'");
        assertEquals(1, ((Number) row2.get("vision")).intValue(), "vision=1 重建后仍为 1");
        assertEquals("kid2", row2.get("key_id"), "第二行凭证也保留");
    }
}
