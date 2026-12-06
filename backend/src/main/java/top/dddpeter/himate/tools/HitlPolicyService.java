package top.dddpeter.himate.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import top.dddpeter.himate.db.SessionMetaStore;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话级 HITL 策略（PLAN-CAPABILITY-UPGRADES 五）：ask（每次问，默认）/ allow_all（全放行）/
 * allow_tools（白名单工具放行）。只做<b>会话级粘滞覆盖</b>，不动 {@code ShellSettings} 全局档位
 * （那仍是出厂基线，会话级只在其上放宽）。
 *
 * <p>存储：app_config {@code tools.hitl.<sessionId>}（JSON），ask 序列化为空串不落行噪音。
 * 生效点在 {@link ShellTools} 的 confirm 分支前：bypass 命中直接跳过确认登记（审计历史仍留痕）。
 *
 * <p><b>永不 bypass 红线（与 Octop 的刻意差异，威胁模型要求）</b>：{@link ShellGuard} 拦截的命令
 * 在 bypass 之前判定，绕不过；{@link FileTools} 的敏感文件写确认也不接 bypass——危险面的确认
 * 永远问人，白名单只对「普通命令免确认」生效。
 */
@Component
public class HitlPolicyService {

    private static final Logger log = LoggerFactory.getLogger(HitlPolicyService.class);

    public static final String ASK = "ask";
    public static final String ALLOW_ALL = "allow_all";
    public static final String ALLOW_TOOLS = "allow_tools";

    public static final Set<String> MODES = Set.of(ASK, ALLOW_ALL, ALLOW_TOOLS);
    /** 永不进白名单的工具名兜底（防御性；即使将来有人把红线工具名加进来也会被剥掉）。 */
    private static final Set<String> NEVER_BYPASS = Set.of("shell.blocked", "file.sensitive");

    /** 白名单条目与长度上限（照抄 Octop：64 个、单名 128 字符）。 */
    private static final int MAX_TOOLS = 64;
    private static final int MAX_TOOL_NAME = 128;

    public static final String CONFIG_KEY_PREFIX = "tools.hitl.";

    /** 一条会话级策略。 */
    public record Policy(String mode, List<String> tools) {
        public static Policy ask() {
            return new Policy(ASK, List.of());
        }

        public boolean bypasses(String toolName) {
            return switch (mode) {
                case ALLOW_ALL -> true;
                case ALLOW_TOOLS -> toolName != null && tools.contains(toolName);
                default -> false;
            };
        }
    }

    private final SessionMetaStore store;
    private final ObjectMapper json = new ObjectMapper();
    private final ConcurrentHashMap<String, Policy> cache = new ConcurrentHashMap<>();

    public HitlPolicyService(SessionMetaStore store) {
        this.store = store;
    }

    /** 会话当前策略（无记录/解析失败回落 ask；查询失败也按 ask——策略只在出问题时收紧）。 */
    public Policy policyOf(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Policy.ask();
        }
        return cache.computeIfAbsent(sessionId, id -> {
            try {
                String stored = store.getConfig(CONFIG_KEY_PREFIX + id);
                if (stored == null || stored.isBlank()) {
                    return Policy.ask();
                }
                var ref = json.readValue(stored, new TypeReference<Policy>() {});
                String mode = MODES.contains(ref.mode()) ? ref.mode() : ASK;
                List<String> tools = ref.tools() == null ? List.of() : sanitizeTools(ref.tools());
                return new Policy(mode, tools);
            } catch (Exception e) {
                log.debug("HITL 策略解析失败，回落 ask: {} {}", sessionId, e.getMessage());
                return Policy.ask();
            }
        });
    }

    /** 是否 bypass 某工具在该会话的确认（无会话上下文一律不 bypass）。 */
    public boolean bypass(String sessionId, String toolName) {
        return policyOf(sessionId).bypasses(toolName);
    }

    /**
     * 设置会话策略并持久化。mode=ask 时白名单清空（与 Octop 同款：ask 序列化不落库）。
     * 非法模式/工具名抛 IllegalArgumentException。
     *
     * @return 归一化后的策略
     */
    public Policy setPolicy(String sessionId, String mode, List<String> tools) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId 不能为空");
        }
        String normalized = mode == null ? ASK : mode.trim().toLowerCase();
        if (!MODES.contains(normalized)) {
            throw new IllegalArgumentException("非法 HITL 档位：" + mode + "（可选 ask/allow_all/allow_tools）");
        }
        Policy policy = ASK.equals(normalized)
                ? Policy.ask()
                : new Policy(normalized, ALLOW_TOOLS.equals(normalized) ? sanitizeTools(tools) : List.of());
        try {
            store.putConfig(CONFIG_KEY_PREFIX + sessionId,
                    ASK.equals(normalized) ? "" : json.writeValueAsString(policy));
        } catch (Exception e) {
            throw new IllegalStateException("HITL 策略持久化失败：" + e.getMessage(), e);
        }
        cache.put(sessionId, policy);
        log.info("会话 HITL 档位: session={} mode={} tools={}", sessionId, policy.mode(), policy.tools());
        return policy;
    }

    /** 白名单规范化：trim/去空去重/剥红线名/上限钳制；超限抛错而不是静默截断（Octop 同款语义取宽）。 */
    private static List<String> sanitizeTools(List<String> tools) {
        if (tools == null || tools.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String raw : tools) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String name = raw.trim();
            if (name.length() > MAX_TOOL_NAME) {
                throw new IllegalArgumentException("工具名过长（>" + MAX_TOOL_NAME + "）：" + name);
            }
            if (NEVER_BYPASS.contains(name)) {
                continue; // 红线名剥掉，不报错（防御性）
            }
            set.add(name);
            if (set.size() > MAX_TOOLS) {
                throw new IllegalArgumentException("白名单工具数超上限 " + MAX_TOOLS);
            }
        }
        return List.copyOf(new ArrayList<>(set));
    }
}
