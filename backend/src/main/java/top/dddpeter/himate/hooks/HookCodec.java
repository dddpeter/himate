package top.dddpeter.himate.hooks;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * hook 执行结果解码（PLAN-HOOKS，照 dsh codec 语义）：
 * <ul>
 *   <li>exit 2 → deny（stderr 为 reason）——CC 的进程级阻断通道；</li>
 *   <li>exit 0 且 stdout 以 {@code {} 开头才试 JSON；坏 JSON 当纯文本（宽容，不报错）；</li>
 *   <li>顶层 {@code decision} 只认 approve/block；{@code hookSpecificOutput.permissionDecision}
 *       只认 allow/deny/ask——两通道不互认，带外伪造一律忽略（Codemie schema 口径）；</li>
 *   <li>{@code hookSpecificOutput.hookEventName} 与当前事件不符 → 事件级字段丢弃（仅记录）；</li>
 *   <li>其他 exit / 超时 / spawn 失败 → 非阻断 none（告警由 runner 记日志）。</li>
 * </ul>
 */
public final class HookCodec {

    private static final Logger log = LoggerFactory.getLogger(HookCodec.class);

    private HookCodec() {
    }

    /** 解码一次 hook 执行结果。exitCode 为 null 表示进程未正常退出（超时强杀/spawn 失败）。 */
    public static HookProtocol.HookOutput decode(String eventName, Integer exitCode, String stdout, String stderr) {
        if (exitCode == null) {
            return HookProtocol.HookOutput.none();
        }
        if (exitCode == 2) {
            String reason = stderr == null || stderr.isBlank() ? "hook 以 exit code 2 阻断" : stderr;
            return HookProtocol.HookOutput.deny(reason);
        }
        if (exitCode != 0) {
            return HookProtocol.HookOutput.none();
        }
        String s = stdout == null ? "" : stdout.strip();
        if (!s.startsWith("{")) {
            return HookProtocol.HookOutput.none();
        }
        try {
            JSONObject o = JSON.parseObject(s);
            if (o == null) {
                return HookProtocol.HookOutput.none();
            }
            int rank = HookProtocol.RANK_NONE;
            String reason = null;
            String decision = o.getString("decision");
            if ("block".equals(decision)) {
                rank = HookProtocol.RANK_DENY;
                reason = firstNonBlank(o.getString("reason"), stderr, "hook decision=block");
            } else if ("approve".equals(decision)) {
                rank = HookProtocol.RANK_ALLOW;
            }
            // continue:false → 粘滞 stop（v2 仅记录）
            boolean stop = o.containsKey("continue") && !o.getBooleanValue("continue");
            String context = null;
            String updatedInput = null;
            JSONObject hso = o.getJSONObject("hookSpecificOutput");
            if (hso != null) {
                String ev = hso.getString("hookEventName");
                if (ev != null && !ev.equals(eventName)) {
                    log.warn("hook 输出 hookEventName={} 与当前事件 {} 不符，事件级字段被丢弃", ev, eventName);
                } else {
                    String pd = hso.getString("permissionDecision");
                    String pr = hso.getString("permissionDecisionReason");
                    if ("deny".equals(pd)) {
                        if (HookProtocol.RANK_DENY > rank) {
                            rank = HookProtocol.RANK_DENY;
                        }
                        reason = firstNonBlank(pr, reason);
                    } else if ("ask".equals(pd)) {
                        if (HookProtocol.RANK_ASK > rank) {
                            rank = HookProtocol.RANK_ASK;
                        }
                        reason = firstNonBlank(pr, reason);
                    } else if ("allow".equals(pd)) {
                        if (HookProtocol.RANK_ALLOW > rank) {
                            rank = HookProtocol.RANK_ALLOW;
                        }
                    }
                    String ac = hso.getString("additionalContext");
                    context = ac == null || ac.isBlank() ? null : ac;
                    updatedInput = parseUpdatedInput(eventName, hso);
                }
            }
            return new HookProtocol.HookOutput(rank, HookProtocol.truncate(reason), context, stop, updatedInput);
        } catch (Exception e) {
            log.debug("hook stdout JSON 解析失败，按纯文本处理: {}", e.getMessage());
            return HookProtocol.HookOutput.none();
        }
    }

    /**
     * 解析 hook 请求的工具入参改写（v2.1：只解析、只告警，<b>不生效</b>）。
     *
     * <p>口径照 dsh hook-protocol：字段只认 {@code hookSpecificOutput.updatedInput}
     * （顶层同名字段属带外伪造，忽略）；须为 JSON 对象；坏格式只丢该字段，
     * 不影响 rank/reason/additionalContext。
     *
     * @return 原始 JSON 串；无改写请求时 null
     */
    private static String parseUpdatedInput(String eventName, JSONObject hso) {
        Object raw = hso.get("updatedInput");
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof JSONObject obj)) {
            log.warn("hook 请求改写工具入参但 updatedInput 不是对象，已忽略该字段: event={}", eventName);
            return null;
        }
        log.warn("hook 请求改写工具入参（updatedInput），本版本不支持改写，参数按原样执行: event={} keys={}",
                eventName, obj.keySet());
        return obj.toJSONString();
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        return b;
    }

    private static String firstNonBlank(String a, String b, String c) {
        String r = firstNonBlank(a, b);
        return r != null ? r : c;
    }
}
