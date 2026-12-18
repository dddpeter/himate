package top.dddpeter.himate.hooks;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * hook 改写登记表（PLAN-HOOKS-REWRITE）：PreToolUse hook 返回 {@code updatedInput} 且放行时，
 * {@link HookToolExecutor} 按改写参数执行并在此登记「会话 + tool_use_id → 生效参数」。
 *
 * <p>读者（三读者一致性铁律）：模型历史（{@code AutoCompactingChatMemory.messages()} 读取时按本表
 * 替换 AiMessage 的 tool_execution_requests arguments）、SSE 工具卡、AgentTurnStore pending。
 *
 * <p>回收：条目 TTL 1 小时，上限 {@value #MAX_ENTRIES} 条，超限整体清空（抄 SessionStart 善后口径）。
 * 总开关 {@code himate.hooks.rewrite-enabled}（application.yml 默认 true；可用环境变量
 * HIMATE_HOOKS_REWRITE_ENABLED=false 覆盖）关闭时登记与查询全部直通——
 * 即 v2.1 行为（解析+告警不生效）。
 */
@Component
public class HookRewriteRegistry {

    /** 条目上限：超出整体清空（粗放回收；改写频率下足够用）。 */
    static final int MAX_ENTRIES = 1000;
    /** 条目存活期（毫秒）。 */
    static final long TTL_MS = 60 * 60 * 1000L;

    private final boolean enabled;

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();

    public HookRewriteRegistry(@Value("${himate.hooks.rewrite-enabled:true}") boolean enabled) {
        this.enabled = enabled;
    }

    /** 测试/无 Spring 构造：显式指定开关。 */
    public static HookRewriteRegistry forTest(boolean enabled) {
        return new HookRewriteRegistry(enabled);
    }

    /** 改写总开关（false = v2.1 行为：解析+告警不生效）。 */
    public boolean isEnabled() {
        return enabled;
    }

    /** 登记一次生效的改写（sessionId 或 toolUseId 为空不登记——无法定位会话，保守不替换）。 */
    public void register(String sessionId, String toolUseId, String updatedInputJson) {
        if (!enabled || sessionId == null || sessionId.isBlank()
                || toolUseId == null || toolUseId.isBlank() || updatedInputJson == null) {
            return;
        }
        if (entries.size() >= MAX_ENTRIES) {
            entries.clear();
        }
        entries.put(key(sessionId, toolUseId), new Entry(updatedInputJson, System.currentTimeMillis()));
    }

    /** 查询生效参数；未登记/已过期/开关关闭返回 null。 */
    public String lookup(String sessionId, String toolUseId) {
        if (!enabled || sessionId == null || toolUseId == null) {
            return null;
        }
        Entry e = entries.get(key(sessionId, toolUseId));
        if (e == null) {
            return null;
        }
        if (System.currentTimeMillis() - e.at > TTL_MS) {
            entries.remove(key(sessionId, toolUseId));
            return null;
        }
        return e.json;
    }

    /** 会话删除时清理该会话全部改写记录（防泄漏；无记录时零开销）。 */
    public void forgetSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank() || entries.isEmpty()) {
            return;
        }
        String prefix = sessionId + "\u0000";
        entries.keySet().removeIf(k -> k.startsWith(prefix));
    }

    private static String key(String sessionId, String toolUseId) {
        return sessionId + "\u0000" + toolUseId;
    }

    private record Entry(String json, long at) {
    }

    /** 当前条目数（测试/诊断用）。 */
    public int size() {
        return entries.size();
    }

    /** 只读快照（测试用）。 */
    Map<String, Entry> snapshotForTest() {
        return Map.copyOf(entries);
    }
}
