package top.dddpeter.himate.channel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 渠道↔会话绑定表（PLAN-CHANNEL-GATEWAY §一）：{@code channel_bindings(channel_type, chat_id,
 * session_id, created_at)}——飞书聊天映射到 HiMate 既有会话（远控）或自动新建会话。
 * 通道自身不知会话，解析全部收口在这里。
 */
@Component
@Order(10)
public class ChannelBindingRegistry implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ChannelBindingRegistry.class);

    private final JdbcTemplate jdbc;

    public ChannelBindingRegistry(@Qualifier("appJdbcTemplate") JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 幂等建表 + 游标列迁移（先于任何业务调用；PLAN-FEISHU-UPGRADE §二.4）。 */
    @Override
    public void run(ApplicationArguments args) {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS channel_bindings (
                    channel_type TEXT NOT NULL,
                    chat_id      TEXT NOT NULL,
                    session_id   TEXT NOT NULL,
                    created_at   INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY (channel_type, chat_id)
                )""");
        addColumnIfMissing("last_message_id", "TEXT");
        addColumnIfMissing("last_message_time", "INTEGER");
        addColumnIfMissing("chat_type", "TEXT");
        log.info("channel_bindings 表就绪");
    }

    /** SQLite 补列（旧表 ALTER 迁移；已存在则跳过）。 */
    private void addColumnIfMissing(String column, String type) {
        List<Map<String, Object>> cols = jdbc.queryForList("PRAGMA table_info(channel_bindings)");
        boolean exists = cols.stream().anyMatch(c -> column.equals(String.valueOf(c.get("name"))));
        if (!exists) {
            jdbc.execute("ALTER TABLE channel_bindings ADD COLUMN " + column + " " + type);
            log.info("channel_bindings 补列: {}", column);
        }
    }

    /** 解析绑定；无绑定返回 empty（调用方决定建会话并调 {@link #bind}）。 */
    public Optional<String> resolve(String channelType, String chatId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT session_id FROM channel_bindings WHERE channel_type=? AND chat_id=?",
                channelType, chatId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(String.valueOf(rows.get(0).get("session_id")));
    }

    /** 落绑定（已存在则更新 session_id——重新绑定到别的会话是合法运维动作）；chatType 供补投递过滤群聊绑定。 */
    public void bind(String channelType, String chatId, String chatType, String sessionId) {
        jdbc.update("""
                INSERT INTO channel_bindings(
                    channel_type, chat_id, chat_type, session_id, created_at)
                VALUES(?,?,?,?,?)
                ON CONFLICT(channel_type, chat_id) DO UPDATE
                SET session_id=excluded.session_id, chat_type=excluded.chat_type""",
                channelType, chatId, chatType, sessionId, System.currentTimeMillis());
        log.info("渠道绑定: type={} chat={} chatType={} -> session={}", channelType, chatId, chatType, sessionId);
    }

    /** 列全部绑定（设置页展示）。 */
    public List<Map<String, Object>> list() {
        return jdbc.queryForList(
                "SELECT channel_type, chat_id, chat_type, session_id, created_at "
                        + "FROM channel_bindings ORDER BY created_at DESC");
    }

    /** 解绑。 */
    public boolean unbind(String channelType, String chatId) {
        int n = jdbc.update("DELETE FROM channel_bindings WHERE channel_type=? AND chat_id=?",
                channelType, chatId);
        if (n > 0) {
            log.info("渠道解绑: type={} chat={}", channelType, chatId);
        }
        return n > 0;
    }

    /**
     * 补投递游标（PLAN-FEISHU-UPGRADE §二.4）：该绑定最后已处理消息的时间与 id。
     * 飞书 om_id 是无序 opaque 串，时间为主判据、id 兜底同刻去重。
     */
    public record Cursor(String messageId, long time) {
    }

    /** 读游标；无记录/从未处理过返回 empty。 */
    public Optional<Cursor> cursor(String channelType, String chatId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT last_message_id, last_message_time FROM channel_bindings
                WHERE channel_type=? AND chat_id=?""", channelType, chatId);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Object id = rows.get(0).get("last_message_id");
        Object time = rows.get(0).get("last_message_time");
        if (id == null || time == null) {
            return Optional.empty();
        }
        return Optional.of(new Cursor(String.valueOf(id), Long.parseLong(String.valueOf(time))));
    }

    /** 写游标（补投递派发完成后调用；绑定不存在则静默跳过——解绑竞态）。 */
    public void setCursor(String channelType, String chatId, String messageId, long time) {
        jdbc.update("""
                UPDATE channel_bindings SET last_message_id=?, last_message_time=?
                WHERE channel_type=? AND chat_id=?""",
                messageId, time, channelType, chatId);
    }
}
