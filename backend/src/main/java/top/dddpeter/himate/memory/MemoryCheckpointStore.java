package top.dddpeter.himate.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageDeserializer;
import dev.langchain4j.data.message.ChatMessageSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import top.dddpeter.himate.db.SessionMetaStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 会话记忆压缩的检查点归档（SQLite）。
 *
 * <p>{@link AutoCompactingChatMemory} 每次压缩（含硬裁剪）把被移出上下文窗口的原始消息整段存这里：
 * 原文全量、可反序列化还原。摘要只有几百字，用户追问早先细节时靠 {@link HistoryRecallTools}
 * 按关键词回到检查点取原文。
 */
@Component
public class MemoryCheckpointStore {

    /** 检查点元数据（不含消息体）。 */
    public record Checkpoint(int seq, String kind, long createdAt, int messageCount, int estTokens, String summary) {}

    /**
     * 归档类型：摘要压缩 / 超过硬上限的裁剪（无摘要）/ 占位降级（工具输出正文被换成占位提示，
     * 原文整段存此）/ 摘要失败诊断（messages 为空，summary 存失败原因，供事后复盘不再黑盒）。
     */
    public static final String KIND_COMPACT = "COMPACT";
    public static final String KIND_HARD_TRIM = "HARD_TRIM";
    public static final String KIND_DEGRADE = "DEGRADE";
    public static final String KIND_COMPACT_FAIL = "COMPACT_FAIL";

    private static final Logger log = LoggerFactory.getLogger(MemoryCheckpointStore.class);
    private static final String META_COLUMNS = "seq, kind, created_at, message_count, est_tokens, summary";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper objectMapper;

    public MemoryCheckpointStore(JdbcTemplate appJdbcTemplate,
                                 PlatformTransactionManager txManager,
                                 ObjectMapper objectMapper) {
        this.jdbc = appJdbcTemplate;
        this.tx = new TransactionTemplate(txManager);
        this.objectMapper = objectMapper;
    }

    /** 归档一段被移出窗口的原始消息；返回会话内递增的检查点序号。 */
    public int save(String sessionId, String kind, List<ChatMessage> messages, int estTokens, String summary) {
        requireSafe(sessionId);
        String json = ChatMessageSerializer.messagesToJson(messages);
        Integer seq = tx.execute(status -> {
            Integer next = jdbc.queryForObject(
                    "SELECT COALESCE(MAX(seq), 0) + 1 FROM memory_checkpoints WHERE session_id = ?",
                    Integer.class, sessionId);
            jdbc.update("INSERT INTO memory_checkpoints (session_id, seq, kind, created_at, message_count,"
                    + " est_tokens, summary, messages) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    sessionId, next, kind, System.currentTimeMillis(), messages.size(), estTokens, summary, json);
            return next;
        });
        return seq == null ? 0 : seq;
    }

    /** 某会话的全部检查点元数据（按序号升序；不查 messages 大列）。 */
    public List<Checkpoint> list(String sessionId) {
        requireSafe(sessionId);
        return jdbc.query("SELECT " + META_COLUMNS + " FROM memory_checkpoints WHERE session_id = ? ORDER BY seq",
                (rs, i) -> new Checkpoint(rs.getInt("seq"), rs.getString("kind"), rs.getLong("created_at"),
                        rs.getInt("message_count"), rs.getInt("est_tokens"), rs.getString("summary")),
                sessionId);
    }

    /** 取某个检查点的原始消息（可原样还原进记忆窗口）；不存在或损坏返回空列表。 */
    public List<ChatMessage> messagesOf(String sessionId, int seq) {
        requireSafe(sessionId);
        List<String> rows = jdbc.queryForList(
                "SELECT messages FROM memory_checkpoints WHERE session_id = ? AND seq = ?",
                String.class, sessionId, seq);
        if (rows.isEmpty()) {
            return List.of();
        }
        try {
            return ChatMessageDeserializer.messagesFromJson(rows.get(0));
        } catch (Exception e) {
            log.warn("检查点反序列化失败: sessionId={} seq={} error={}", sessionId, seq, e.getMessage());
            return List.of();
        }
    }

    /** 某个检查点的原始消息（按不透明 JSON 对象返回，接口展示用）；不存在返回 null。 */
    public List<Object> messagesAsJson(String sessionId, int seq) {
        requireSafe(sessionId);
        List<String> rows = jdbc.queryForList(
                "SELECT messages FROM memory_checkpoints WHERE session_id = ? AND seq = ?",
                String.class, sessionId, seq);
        if (rows.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.readValue(rows.get(0), objectMapper.getTypeFactory()
                    .constructCollectionType(List.class, Object.class));
        } catch (IOException e) {
            log.warn("检查点解析失败: sessionId={} seq={} error={}", sessionId, seq, e.getMessage());
            return new ArrayList<>();
        }
    }

    /** 删除某会话的全部检查点（随会话删除）。 */
    public void deleteSession(String sessionId) {
        requireSafe(sessionId);
        jdbc.update("DELETE FROM memory_checkpoints WHERE session_id = ?", sessionId);
    }

    private static void requireSafe(String sessionId) {
        if (sessionId == null || !SessionMetaStore.SAFE_ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("非法的 sessionId");
        }
    }
}
