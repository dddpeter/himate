package top.dddpeter.himate.hooks;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import top.dddpeter.himate.model.SseEvent;
import top.dddpeter.himate.tools.ShellConfirmService;
import top.dddpeter.himate.tools.ShellSettings;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * hook 编排（PLAN-HOOKS）：UserPromptSubmit / SessionStart / Stop 三个生命周期的
 * 执行与决策落地；Pre/PostToolUse 由 {@link HookToolExecutor} 经本类方法执行。
 *
 * <p>决策落地口径：
 * <ul>
 *   <li>PreToolUse deny → isError 错误文本（带换路指引，模型看到后换路不硬撞）；</li>
 *   <li>PreToolUse ask → {@link ShellConfirmService} 确认卡（kind="hook"，回执复用
 *       {@code POST /tools/shell/{confirmId}}；无会话上下文保守拒绝）；</li>
 *   <li>UserPromptSubmit deny/ask → 本轮直接收口为提示文本，不进模型；allow/none 时
 *       additionalContext 追加到用户消息尾部；</li>
 *   <li>SessionStart additionalContext → 会话首回合一次性注入用户消息（进程内去重）；</li>
 *   <li>Stop / PostToolUse → v2 notify-only：审计日志 + SSE hook 轨迹，deny 不改变行为。</li>
 *   <li>updatedInput（hook 请求改写工具入参）→ v2.1 只解析不生效：审计日志 + SSE notice 显式告警。</li>
 * </ul>
 *
 * <p>SSE：{@link HookNotifier} 按会话注册（流式链路进 hub 前挂上、收尾摘除，与确认卡
 * notifier 同款机制）；hook 执行轨迹经 {@code SseEvent.hook} 透出到前端思考过程区。
 */
@Component
public class HookService {

    private static final Logger log = LoggerFactory.getLogger(HookService.class);

    /** SessionStart 去重表上限：超出整体清空（粗放回收；会话数量级下足够用）。 */
    private static final int MAX_SESSION_START_TRACKED = 512;

    /** v2.1 提示文案：hook 请求改写工具入参但本版本不生效（解析+告警，不阻断决策）。 */
    public static final String UPDATED_INPUT_NOTICE = "hook 请求改写工具参数，本版本未生效（参数按原样执行）";

    /** v3 提示文案：改写已生效（开关开启 + 放行路径 + 工具在允许清单内）。 */
    public static final String UPDATED_INPUT_APPLIED_NOTICE = "hook 已改写工具参数，按改写后参数执行";

    private final HookRegistry registry;
    private final HookRunner runner;
    private final ShellSettings shellSettings;
    private final ShellConfirmService confirmService;
    /** 改写登记表（PLAN-HOOKS-REWRITE）：可为 null（测试/未装配），null 时改写不生效。 */
    private final HookRewriteRegistry rewrites;

    /** 会话级 hook 事件推送监听（流式链路持有；同步链路无 hub 不注册、仅日志审计）。 */
    private final ConcurrentHashMap<String, HookNotifier> notifiers = new ConcurrentHashMap<>();
    /** SessionStart 已发会话（进程内去重；会话新回合不重发）。 */
    private final Set<String> sessionStartFired = ConcurrentHashMap.newKeySet();

    /** hook 事件推送监听：把 SSE 事件交给当前会话的流 hub。 */
    public interface HookNotifier {
        void onEvent(SseEmitter.SseEventBuilder event);
    }

    /** UserPromptSubmit 门禁结果：blocked=true 时本轮不进模型；additionalContext 追加到消息尾。 */
    public record PromptGate(boolean blocked, String notice, String additionalContext) {
        public static final PromptGate PASS = new PromptGate(false, null, null);
    }

    public HookService(HookRegistry registry, HookRunner runner,
                       ShellSettings shellSettings, ShellConfirmService confirmService) {
        this(registry, runner, shellSettings, confirmService, null);
    }

    @Autowired
    public HookService(HookRegistry registry, HookRunner runner,
                       ShellSettings shellSettings, ShellConfirmService confirmService,
                       HookRewriteRegistry rewrites) {
        this.registry = registry;
        this.runner = runner;
        this.shellSettings = shellSettings;
        this.confirmService = confirmService;
        this.rewrites = rewrites;
    }

    /** 挂/摘某会话的 hook 事件推送监听（传 null 即摘除）。 */
    public void setHookNotifier(String sessionId, HookNotifier notifier) {
        if (sessionId == null) {
            return;
        }
        if (notifier == null) {
            notifiers.remove(sessionId);
        } else {
            notifiers.put(sessionId, notifier);
        }
    }

    /** 是否配置了任何 hook（无配置全链路零开销直通）。 */
    public boolean hasHooks() {
        return registry.hasHooks();
    }

    // ==================== UserPromptSubmit ====================

    /**
     * 用户消息入口门禁：deny/ask → blocked（不进模型）；allow/none → 放行并携带
     * additionalContext（可 null）。
     */
    public PromptGate checkUserPrompt(String sessionId, String prompt) {
        if (!registry.hasHooks()) {
            return PromptGate.PASS;
        }
        String payload = HookEvent.userPromptSubmit(sessionId, cwdString(sessionId), prompt);
        HookProtocol.HookOutput out = runEvent(HookEvent.USER_PROMPT_SUBMIT, sessionId, null, payload);
        if (out.rank() >= HookProtocol.RANK_ASK) {
            String why = out.reason() == null ? "hook 拦截" : out.reason();
            return new PromptGate(true,
                    "本条消息被用户 hook 策略拦截（" + HookProtocol.rankName(out.rank()) + "）：" + why, null);
        }
        return new PromptGate(false, null, out.additionalContext());
    }

    // ==================== SessionStart ====================

    /** 会话首回合一次性取 SessionStart 附加上下文（去重；未配置/重复调用返回 null）。 */
    public String sessionStartContext(String sessionId) {
        if (!registry.hasHooks() || sessionId == null || sessionId.isBlank()) {
            return null;
        }
        if (sessionStartFired.size() > MAX_SESSION_START_TRACKED) {
            sessionStartFired.clear();
        }
        if (!sessionStartFired.add(sessionId)) {
            return null;
        }
        String payload = HookEvent.sessionStart(sessionId, cwdString(sessionId), "startup");
        HookProtocol.HookOutput out = runEvent(HookEvent.SESSION_START, sessionId, "startup", payload);
        return out.additionalContext();
    }

    // ==================== PreToolUse（HookToolExecutor 调用） ====================

    /** PreToolUse 评估结果：blocked 非 null=拦截文本；updatedInput 非 null=hook 请求改写（放行路径）。
     *  ask 已在评估内走完确认卡（未批准即 blocked）。 */
    public record PreToolEval(String blocked, String updatedInput) {
        public static final PreToolEval PASS = new PreToolEval(null, null);
    }

    /**
     * PreToolUse 门禁。@return null=放行；非 null=已拦截的错误文本（isError 喂回模型）。
     * ask 走确认卡：等待期间阻塞工具线程（与危险命令确认同款阻塞语义）。
     */
    public String preToolUseBlock(String sessionId, String toolName, String toolInputJson, String toolUseId) {
        return preToolUseEvaluate(sessionId, toolName, toolInputJson, toolUseId).blocked();
    }

    /** PreToolUse 评估（PLAN-HOOKS-REWRITE）：拦截判定与改写请求一并返回。 */
    public PreToolEval preToolUseEvaluate(String sessionId, String toolName, String toolInputJson, String toolUseId) {
        if (!registry.hasHooks()) {
            return PreToolEval.PASS;
        }
        String payload = HookEvent.preToolUse(sessionId, cwdString(sessionId), toolName, toolInputJson, toolUseId);
        HookProtocol.HookOutput out = runEvent(HookEvent.PRE_TOOL_USE, sessionId, toolName, payload);
        if (out.rank() == HookProtocol.RANK_DENY) {
            return new PreToolEval(denyText(toolName, out.reason()), null);
        }
        if (out.rank() == HookProtocol.RANK_ASK) {
            boolean approved = askViaCard(sessionId, toolName, out.reason());
            if (!approved) {
                return new PreToolEval(denyText(toolName, "用户拒绝或未在时限内确认（hook ask）："
                        + (out.reason() == null ? "hook 请求人工确认" : out.reason())), null);
            }
        }
        return new PreToolEval(null, out.updatedInput());
    }

    /** 改写登记表（HookToolExecutor 登记用；可为 null）。 */
    public HookRewriteRegistry rewrites() {
        return rewrites;
    }

    /** 改写生效参数查询（SSE 工具卡/turnStore 用；未命中或开关关闭返回 null）。 */
    public String rewriteLookup(String sessionId, String toolUseId) {
        return rewrites == null ? null : rewrites.lookup(sessionId, toolUseId);
    }

    /** 改写是否生效（总开关 + 登记表已装配）。 */
    public boolean rewriteEnabled() {
        return rewrites != null && rewrites.isEnabled();
    }

    /** 改写生效的 SSE 轨迹（HookToolExecutor 换参执行后调用；无会话/无监听时零开销）。 */
    public void notifyRewriteApplied(String sessionId, String toolName) {
        sendEvent(sessionId, SseEvent.hook(HookEvent.PRE_TOOL_USE, toolName, "allow", null,
                UPDATED_INPUT_APPLIED_NOTICE, 0L));
        log.info("hook 改写工具入参已生效（SSE notice 已发）: session={} tool={}", sessionId, toolName);
    }

    // ==================== PostToolUse ====================

    /** PostToolUse 审计：结果照常返回给模型，deny/block 仅记录不生效（v2 口径）。 */
    public void postToolUseAudit(String sessionId, String toolName, String toolInputJson,
                                 String toolUseId, String resultText) {
        postToolUseAudit(sessionId, toolName, toolInputJson, toolUseId, resultText, null);
    }

    /** PostToolUse 审计（改写双存）：originalInputJson 非 null 时 payload 同时携带原参与生效参数。 */
    public void postToolUseAudit(String sessionId, String toolName, String toolInputJson,
                                 String toolUseId, String resultText, String originalInputJson) {
        if (!registry.hasHooks()) {
            return;
        }
        String payload = HookEvent.postToolUse(sessionId, cwdString(sessionId), toolName,
                toolInputJson, toolUseId, truncateResponse(resultText), originalInputJson);
        runEvent(HookEvent.POST_TOOL_USE, sessionId, toolName, payload);
    }

    // ==================== Stop ====================

    /** Stop hook（v2 notify-only）：deny 仅审计与 SSE 轨迹，不改变回合结束行为。 */
    public void stopHook(String sessionId) {
        if (!registry.hasHooks()) {
            return;
        }
        String payload = HookEvent.stop(sessionId, cwdString(sessionId));
        runEvent(HookEvent.STOP, sessionId, null, payload);
    }

    // ==================== 内部 ====================

    /** 执行一个事件并透出 SSE 轨迹（未配置该事件时零开销）。 */
    private HookProtocol.HookOutput runEvent(String eventName, String sessionId, String subject, String payload) {
        List<HookProtocol.MatcherGroup> groups = registry.groupsFor(eventName);
        if (groups.isEmpty()) {
            return HookProtocol.HookOutput.none();
        }
        long started = System.currentTimeMillis();
        Path cwd = sessionCwd(sessionId);
        HookProtocol.HookOutput out = runner.runAll(eventName, groups, subject, payload, sessionId, cwd);
        // v3：hook 请求改写工具入参——开关关闭时只解析不生效，显式告警；开关开启时由
        // HookToolExecutor 换参执行并发「已改写」notice（此处不重复告警）
        String notice = out.updatedInput() == null ? null
                : rewriteEnabled() ? null : UPDATED_INPUT_NOTICE;
        sendEvent(sessionId, SseEvent.hook(eventName, subject, HookProtocol.rankName(out.rank()),
                out.reason(), notice, System.currentTimeMillis() - started));
        if (out.rank() >= HookProtocol.RANK_ASK) {
            log.info("hook 决策: event={} subject={} rank={} reason={}",
                    eventName, subject, HookProtocol.rankName(out.rank()), out.reason());
        }
        if (notice != null) {
            log.warn("hook 请求改写工具入参，改写开关未开启（参数按原样执行）: event={} subject={} updatedInput={}",
                    eventName, subject, out.updatedInput());
        }
        return out;
    }

    /** hook ask → 确认卡（kind=hook，回执走既有 /tools/shell/{confirmId} 端点）。 */
    private boolean askViaCard(String sessionId, String toolName, String reason) {
        if (sessionId == null || sessionId.isBlank()) {
            // 无会话上下文没人能回执（同步重载等内部调用），保守拒绝
            log.warn("hook ask 无会话上下文，保守拒绝: tool={}", toolName);
            return false;
        }
        String desc = "hook 请求确认工具调用：「" + toolName + "」"
                + (reason == null ? "" : "（原因：" + reason + "）");
        String id = confirmService.request(sessionId, toolName, desc, "hook");
        sendEvent(sessionId, SseEvent.confirmRequired(id, desc, "hook"));
        log.info("hook ask 等待确认: id={} tool={} session={}", id, toolName, sessionId);
        return confirmService.await(id, HookProtocol.ASK_TIMEOUT_SECONDS, sessionId);
    }

    /** 会话工作目录（hook payload cwd / 进程目录 / CLAUDE_PROJECT_DIR 同源）。 */
    private Path sessionCwd(String sessionId) {
        try {
            Path dir = shellSettings.defaultCwd(sessionId);
            return dir != null && Files.isDirectory(dir) ? dir : null;
        } catch (Exception e) {
            return null;
        }
    }

    private String cwdString(String sessionId) {
        Path dir = sessionCwd(sessionId);
        return dir == null ? "" : dir.toString();
    }

    private void sendEvent(String sessionId, SseEmitter.SseEventBuilder event) {
        if (sessionId == null) {
            return;
        }
        HookNotifier n = notifiers.get(sessionId);
        if (n != null) {
            try {
                n.onEvent(event);
            } catch (Exception ignored) {
                // 推送失败不影响 hook 决策
            }
        }
    }

    /** tool_response 截断（防大结果刷爆 hook stdin）。 */
    private static String truncateResponse(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= HookProtocol.MAX_OUTPUT_CHARS ? s : s.substring(0, HookProtocol.MAX_OUTPUT_CHARS);
    }

    /** deny 文本：带换路指引（ToolRepetitionGuard/McpToolGuard 口径——防弱模型原样硬撞）。 */
    private static String denyText(String toolName, String reason) {
        return "【工具调用被用户 hook 策略拦截】工具「" + toolName + "」的本次调用已被拒绝"
                + "（原因：" + (reason == null ? "hook deny" : reason) + "）。"
                + "该拦截不代表任务失败：请换一种方式完成同一目标（换用其他工具、调整参数或缩小范围）；"
                + "若确认拦截不合理，向用户说明并等待指示。不要原样重试同一调用。";
    }
}
