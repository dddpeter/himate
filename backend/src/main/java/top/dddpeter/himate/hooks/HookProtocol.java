package top.dddpeter.himate.hooks;

import java.util.ArrayList;
import java.util.List;

/**
 * Hook 协议模型（PLAN-HOOKS，2026-12-17）：配置条目 + 方言中立执行结果 + 多 hook 合并语义。
 *
 * <p>配置形态兼容 Claude Code hooks.json：{@code {"PreToolUse":[{"matcher":"Bash|Read",
 * "hooks":[{"type":"command","command":"...","timeout":60}]}]}}——用户现成配置可直接复用。
 *
 * <p>合并语义（照 DeepSeek Harness merge.ts）：多 hook 串行执行后折叠，
 * 权限 rank 取最高（deny &gt; ask &gt; allow &gt; none）；reason 只保留胜出档的（{@code \n\n} 连接）；
 * additionalContext 按序累积；{@code continue:false} 置粘滞 stop（v2 仅记录，无 run 级效果）。
 */
public final class HookProtocol {

    /** 权限 rank：deny > ask > allow > none（merge 取最高）。 */
    public static final int RANK_NONE = 0;
    public static final int RANK_ALLOW = 1;
    public static final int RANK_ASK = 2;
    public static final int RANK_DENY = 3;

    /** 单 hook 默认超时（秒；CC 默认 600s 太长，hook 应短平快，取折中值）。 */
    public static final int DEFAULT_TIMEOUT_SECONDS = 60;
    /** hook ask 确认卡等待上限（秒）。 */
    public static final int ASK_TIMEOUT_SECONDS = 120;
    /** stdout/stderr 读取上限（字符）。 */
    public static final int MAX_OUTPUT_CHARS = 64 * 1024;
    /** reason 展示截断（字符）。 */
    public static final int MAX_REASON_CHARS = 500;

    private HookProtocol() {
    }

    /** 单条 command hook（CC schema：{"type":"command","command":"...","timeout":60}）。 */
    public record CommandHook(String command, Integer timeout) {
        /** 生效超时（秒）：未配置或非法值回落默认。 */
        public int timeoutSeconds() {
            return timeout == null || timeout < 1 ? DEFAULT_TIMEOUT_SECONDS : timeout;
        }
    }

    /** 一个事件下的一组匹配条目：matcher 命中 subject → 串行执行 hooks。 */
    public record MatcherGroup(String matcher, List<CommandHook> hooks) {
    }

    /**
     * 方言中立执行结果：rank + reason + 附加上下文 + continue:false 粘滞标记 + 请求改写的工具入参。
     *
     * @param updatedInput hook 请求的工具入参改写（原始 JSON 串）；v2.1 只解析不生效——
     *                   非 null 即代表「hook 请求改写但本版本未生效」，须告警（见 HookCodec/HookService）
     */
    public record HookOutput(int rank, String reason, String additionalContext, boolean continueFalse,
                             String updatedInput) {

        public static HookOutput none() {
            return new HookOutput(RANK_NONE, null, null, false, null);
        }

        public static HookOutput allow() {
            return new HookOutput(RANK_ALLOW, null, null, false, null);
        }

        public static HookOutput deny(String reason) {
            return new HookOutput(RANK_DENY, truncate(reason), null, false, null);
        }

        public static HookOutput ask(String reason) {
            return new HookOutput(RANK_ASK, truncate(reason), null, false, null);
        }

        /** 附加上下文（不改变决策 rank）。 */
        public HookOutput withContext(String context) {
            return new HookOutput(rank, reason, context, continueFalse, updatedInput);
        }

        /** 挂上 hook 请求的工具入参改写（v2.1 只记录不生效）。 */
        public HookOutput withUpdatedInput(String updatedInputJson) {
            return new HookOutput(rank, reason, additionalContext, continueFalse, updatedInputJson);
        }
    }

    /**
     * 合并多 hook 结果（dsh merge 语义）：rank 取最高；reason 只留胜出档（{@code \n\n} 连接）；
     * additionalContext 按序累积；{@code continue:false} 任一命中即粘滞。
     */
    public static HookOutput merge(List<HookOutput> outputs) {
        if (outputs == null || outputs.isEmpty()) {
            return HookOutput.none();
        }
        int rank = RANK_NONE;
        List<String> reasons = new ArrayList<>();
        StringBuilder ctx = new StringBuilder();
        boolean stop = false;
        String updatedInput = null;
        for (HookOutput o : outputs) {
            if (o == null) {
                continue;
            }
            if (o.rank() > rank) {
                rank = o.rank();
                reasons = new ArrayList<>();
            }
            if (o.rank() == rank && o.reason() != null && !o.reason().isBlank()) {
                reasons.add(o.reason());
            }
            if (o.additionalContext() != null && !o.additionalContext().isBlank()) {
                if (ctx.length() > 0) {
                    ctx.append("\n\n");
                }
                ctx.append(o.additionalContext());
            }
            stop = stop || o.continueFalse();
            if (updatedInput == null && o.updatedInput() != null && !o.updatedInput().isBlank()) {
                updatedInput = o.updatedInput();
            }
        }
        String reason = reasons.isEmpty() ? null : String.join("\n\n", reasons);
        String context = ctx.length() == 0 ? null : ctx.toString();
        return new HookOutput(rank, reason, context, stop, updatedInput);
    }

    /** rank → 展示名（审计日志/SSE 用）。 */
    public static String rankName(int rank) {
        return switch (rank) {
            case RANK_DENY -> "deny";
            case RANK_ASK -> "ask";
            case RANK_ALLOW -> "allow";
            default -> "none";
        };
    }

    /** reason 统一截断（防失控脚本刷屏）。 */
    public static String truncate(String s) {
        if (s == null) {
            return null;
        }
        String t = s.strip();
        if (t.isEmpty()) {
            return null;
        }
        return t.length() <= MAX_REASON_CHARS ? t : t.substring(0, MAX_REASON_CHARS) + "…(已截断)";
    }
}
