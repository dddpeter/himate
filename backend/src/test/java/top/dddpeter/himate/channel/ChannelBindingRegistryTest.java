package top.dddpeter.himate.channel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import top.dddpeter.himate.db.DbConfig;

import java.nio.file.Path;
import java.sql.Driver;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ChannelBindingRegistry 单测：绑定/解绑/重绑（真实 SQLite 内存表语义）。 */
class ChannelBindingRegistryTest {

    @TempDir
    Path tempDir;

    private ChannelBindingRegistry registry() throws Exception {
        SimpleDriverDataSource ds = new SimpleDriverDataSource();
        ds.setDriverClass(Class.forName("org.sqlite.JDBC").asSubclass(Driver.class));
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("himate.db").toAbsolutePath());
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        DbConfig.initSchema(jdbc);
        return new ChannelBindingRegistry(jdbc);
    }

    @Test
    void 绑定解析与重绑() throws Exception {
        ChannelBindingRegistry r = registry();
        r.run(null); // 建表
        assertTrue(r.resolve("feishu", "oc_1").isEmpty(), "未绑定返回 empty");

        r.bind("feishu", "oc_1", "p2p", "sess-a");
        assertEquals(Optional.of("sess-a"), r.resolve("feishu", "oc_1"));

        // 重绑到别的会话（合法运维动作）
        r.bind("feishu", "oc_1", "p2p", "sess-b");
        assertEquals(Optional.of("sess-b"), r.resolve("feishu", "oc_1"));
        assertEquals(1, r.list().size(), "同 chat 只有一行（ON CONFLICT 更新）");
    }

    @Test
    void 解绑与渠道隔离() throws Exception {
        ChannelBindingRegistry r = registry();
        r.run(null);
        r.bind("feishu", "oc_1", "p2p", "sess-a");
        r.bind("dingtalk", "oc_1", "p2p", "sess-b"); // 同 chatId 不同渠道互不干扰

        assertEquals(Optional.of("sess-a"), r.resolve("feishu", "oc_1"));
        assertEquals(Optional.of("sess-b"), r.resolve("dingtalk", "oc_1"));

        assertTrue(r.unbind("feishu", "oc_1"));
        assertFalse(r.resolve("feishu", "oc_1").isPresent());
        assertTrue(r.resolve("dingtalk", "oc_1").isPresent(), "解绑 feishu 不影响 dingtalk");
        assertFalse(r.unbind("feishu", "oc_1"), "重复解绑返回 false");
    }

    @Test
    void 游标读写与迁移幂等() throws Exception {
        ChannelBindingRegistry r = registry();
        r.run(null);
        assertTrue(r.cursor("feishu", "oc_1").isEmpty(), "无绑定游标 empty");

        r.bind("feishu", "oc_1", "p2p", "sess-a");
        assertTrue(r.cursor("feishu", "oc_1").isEmpty(), "刚绑定未处理过游标 empty");

        r.setCursor("feishu", "oc_1", "om_1", 1700000000000L);
        ChannelBindingRegistry.Cursor c = r.cursor("feishu", "oc_1").orElseThrow();
        assertEquals("om_1", c.messageId());
        assertEquals(1700000000000L, c.time());

        r.setCursor("feishu", "oc_1", "om_2", 1700000009999L);
        assertEquals("om_2", r.cursor("feishu", "oc_1").orElseThrow().messageId(), "游标可推进");

        r.run(null); // 二次 run：迁移幂等不炸
        assertEquals("om_2", r.cursor("feishu", "oc_1").orElseThrow().messageId(), "迁移不动数据");
        // 渠道隔离：另一渠道游标独立
        r.bind("dingtalk", "oc_1", "p2p", "sess-b");
        assertTrue(r.cursor("dingtalk", "oc_1").isEmpty());
    }

    @Test
    void 绑定记录聊天类型供补投递过滤() throws Exception {
        ChannelBindingRegistry r = registry();
        r.run(null);
        r.bind("feishu", "oc_group", "group", "sess-g");
        r.bind("feishu", "oc_p2p", "p2p", "sess-p");
        var byChat = r.list().stream().collect(java.util.stream.Collectors.toMap(
                row -> String.valueOf(row.get("chat_id")), row -> String.valueOf(row.get("chat_type"))));
        assertEquals("group", byChat.get("oc_group"), "list() 带 chat_type 列");
        assertEquals("p2p", byChat.get("oc_p2p"));
    }
}
