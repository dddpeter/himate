package top.dddpeter.himate.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.dddpeter.himate.tools.StoragePathService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import top.dddpeter.himate.db.SessionMetaStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 会话展示消息持久化（SQLite）。
 *
 * <p>展示层消息（聊天气泡）由前端 localStorage 为主存储，本组件提供服务端副本用于跨浏览器/跨设备同步：
 * 前端防抖 PUT 全量列表，加载会话时 GET 拉取合并。消息体结构由前端定义，按不透明 JSON 存入
 * messages 表（payload 列），仅提取 timestamp 供排序。
 *
 * <p>兼容：旧版副本是 JSON 文件（{storage.local-path}/sessions/{sessionId}.json），
 * 读取时发现库中无记录而文件存在则自动迁移入库。
 */
@Component
public class SessionMessageStore {

    private static final Logger log = LoggerFactory.getLogger(SessionMessageStore.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper objectMapper;
    private final StoragePathService storagePaths;

    public SessionMessageStore(StoragePathService storagePaths,
                               ObjectMapper objectMapper,
                               JdbcTemplate appJdbcTemplate,
                               org.springframework.transaction.PlatformTransactionManager txManager) {
        this.jdbc = appJdbcTemplate;
        this.tx = new TransactionTemplate(txManager);
        this.objectMapper = objectMapper;
        this.storagePaths = storagePaths;
    }

    /** 旧版 JSON 副本目录（运行时可变：设置页切存储根后跟随新根，2026-12-11）。 */
    private Path legacyDir() {
        return storagePaths.root().resolve("sessions");
    }

    /** 单条消息 payload 落库上限（字符）：超过则截断 toolCalls[].output（首尾各保留一半）。前端 pushView 已做同口径截断，此处兜底其他客户端/渠道。 */
    static final int MAX_PAYLOAD_CHARS = 400_000;
    /** 截断时 toolCalls[].output 首尾各保留的字符数。 */
    static final int TOOL_OUTPUT_KEEP = 20_000;

    /** 全量保存某会话的消息列表（事务内先清后插，幂等覆盖）。会话行不存在则拒绝（防已删会话的消息经合并推送"复活"）。 */
    public void save(String sessionId, List<Object> messages) {
        if (!SessionMetaStore.SAFE_ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("非法的 sessionId");
        }
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sessions WHERE id = ?", Integer.class, sessionId);
        if (count == null || count == 0) {
            log.warn("会话不存在，跳过消息副本落盘: sessionId={}", sessionId);
            return;
        }
        tx.executeWithoutResult(status -> {
            jdbc.update("DELETE FROM messages WHERE session_id = ?", sessionId);
            for (Object message : messages) {
                try {
                    String payload = objectMapper.writeValueAsString(capToolOutputs(message));
                    long ts = extractTimestamp(message);
                    jdbc.update("INSERT OR REPLACE INTO messages (session_id, id, payload, timestamp)"
                        + " VALUES (?, ?, ?, ?)",
                            sessionId, extractId(message), payload, ts);
                } catch (IOException e) {
                    log.warn("消息序列化失败，跳过该条: {}", e.getMessage());
                }
            }
        });
        // 副本已入库，清理旧 JSON 文件
        deleteLegacyFile(sessionId);
    }

    /**
     * 落库前对超大消息截断 toolCalls[].output：单条 payload 超 {@link #MAX_PAYLOAD_CHARS} 才触发，
     * 每条 output 首尾各保留 {@link #TOOL_OUTPUT_KEEP} 字符并插入截断标记。完整原文在模型侧记忆/检查点，
     * 落库副本只服务跨端展示，不承担回溯（2026-12-23 性能审计 P0：单条 3.95MB 中 97% 是工具输出）。
     */
    private Object capToolOutputs(Object message) {
        if (!(message instanceof Map<?, ?> map)) {
            return message;
        }
        Object raw = map.get("toolCalls");
        if (!(raw instanceof List<?> toolCalls) || toolCalls.isEmpty()) {
            return message;
        }
        long total = 0;
        for (Object tc : toolCalls) {
            if (tc instanceof Map<?, ?> m && m.get("output") instanceof String s) {
                total += s.length();
            }
        }
        if (total <= MAX_PAYLOAD_CHARS) {
            return message;
        }
        List<Object> capped = new ArrayList<>(toolCalls.size());
        for (Object tc : toolCalls) {
            if (tc instanceof Map<?, ?> m && m.get("output") instanceof String s && s.length() > TOOL_OUTPUT_KEEP * 2) {
                Map<Object, Object> copy = new java.util.LinkedHashMap<>(m);
                copy.put("output", s.substring(0, TOOL_OUTPUT_KEEP)
                    + "\n\n…[已截断，原始 " + s.length() + " 字符，完整内容在模型侧记忆/检查点]…\n\n"
                    + s.substring(s.length() - TOOL_OUTPUT_KEEP));
                capped.add(copy);
            } else {
                capped.add(tc);
            }
        }
        Map<Object, Object> copy = new java.util.LinkedHashMap<>(map);
        copy.put("toolCalls", capped);
        log.info("消息副本工具输出超限已截断: toolCalls={} outputChars={}", toolCalls.size(), total);
        return copy;
    }

    /** 读取某会话的消息列表（按消息时间排序）；库中无记录时尝试迁移旧 JSON 文件。 */
    public List<Object> load(String sessionId) {
        if (!SessionMetaStore.SAFE_ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("非法的 sessionId");
        }
        List<String> payloads = jdbc.queryForList(
                "SELECT payload FROM messages WHERE session_id = ? ORDER BY timestamp, rowid",
                String.class, sessionId);
        if (payloads.isEmpty()) {
            migrateLegacyFile(sessionId);
            payloads = jdbc.queryForList(
                    "SELECT payload FROM messages WHERE session_id = ? ORDER BY timestamp, rowid",
                    String.class, sessionId);
        }
        List<Object> result = new ArrayList<>(payloads.size());
        for (String payload : payloads) {
            try {
                result.add(objectMapper.readValue(payload, Object.class));
            } catch (IOException e) {
                log.warn("消息反序列化失败，跳过该条: {}", e.getMessage());
            }
        }
        return result;
    }

    /** 删除某会话的消息副本（随会话删除）。 */
    public void delete(String sessionId) {
        if (!SessionMetaStore.SAFE_ID.matcher(sessionId).matches()) {
            throw new IllegalArgumentException("非法的 sessionId");
        }
        jdbc.update("DELETE FROM messages WHERE session_id = ?", sessionId);
        deleteLegacyFile(sessionId);
    }

    /** 旧 JSON 副本迁移入库（一次性的懒迁移，文件保留不删）。 */
    private void migrateLegacyFile(String sessionId) {
        Path file = legacyDir().resolve(sessionId + ".json");
        if (!Files.isRegularFile(file)) {
            return;
        }
        try {
            List<Object> messages = objectMapper.readValue(file.toFile(),
                    objectMapper.getTypeFactory().constructCollectionType(List.class, Object.class));
            tx.executeWithoutResult(status -> {
                for (Object message : messages) {
                    try {
                        jdbc.update("INSERT OR IGNORE INTO messages (session_id, id, payload, timestamp)"
                        + " VALUES (?, ?, ?, ?)",
                                sessionId, extractId(message), objectMapper.writeValueAsString(message),
                                extractTimestamp(message));
                    } catch (IOException ignored) {
                    }
                }
            });
            log.info("已迁移旧会话消息副本: {}（{} 条）", sessionId, messages.size());
        } catch (IOException e) {
            log.warn("旧会话消息副本迁移失败 {}: {}", sessionId, e.getMessage());
        }
    }

    private void deleteLegacyFile(String sessionId) {
        try {
            Files.deleteIfExists(legacyDir().resolve(sessionId + ".json"));
        } catch (IOException e) {
            log.warn("旧会话消息副本清理失败 {}: {}", sessionId, e.getMessage());
        }
    }

    private static String extractId(Object message) {
        if (message instanceof Map<?, ?> map && map.get("id") != null) {
            return String.valueOf(map.get("id"));
        }
        return "msg-" + System.nanoTime();
    }

    private static long extractTimestamp(Object message) {
        if (message instanceof Map<?, ?> map && map.get("timestamp") instanceof Number n) {
            return n.longValue();
        }
        return 0L;
    }
}
