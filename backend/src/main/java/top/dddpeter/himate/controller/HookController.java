package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.hooks.HookEvent;
import top.dddpeter.himate.hooks.HookProtocol;
import top.dddpeter.himate.hooks.HookRegistry;
import top.dddpeter.himate.hooks.HookRunner;
import top.dddpeter.himate.hooks.HookService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * hook 管理端点（PLAN-HOOKS，仿 {@link McpController} 风格）：配置回读、热重载、
 * 单事件干跑测试。
 *
 * <p>test 端点会真实执行命中的 hook 命令（stdin 喂合成 payload），用于配置调试——
 * 与 mcp「连接测试」同一信任面（本机已鉴权用户发起）。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class HookController {

    private static final Logger log = LoggerFactory.getLogger(HookController.class);

    private final HookRegistry registry;
    private final HookRunner runner;
    private final HookService hookService;

    public HookController(HookRegistry registry, HookRunner runner, HookService hookService) {
        this.registry = registry;
        this.runner = runner;
        this.hookService = hookService;
    }

    /** hook 状态总览：计数、配置路径、加载时间、两级配置原文。 */
    @GetMapping("/hooks")
    public Map<String, Object> list() {
        Map<String, Object> m = snapshot(null);
        m.put("ok", true);
        return m;
    }

    /** 重新读取两级 hooks.json（原子替换快照；失败降级为 0 hook + lastError）。 */
    @PostMapping("/hooks/reload")
    public Map<String, Object> reload() {
        try {
            registry.reload();
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("hook 配置重载失败: {}", msg);
            Map<String, Object> m = snapshot("重载失败：" + msg);
            m.put("ok", false);
            m.put("error", "重载失败：" + msg);
            return m;
        }
        Map<String, Object> m = snapshot("已重载：" + registry.hookCount() + " 条 hook / "
                + registry.eventCount() + " 个事件");
        m.put("ok", true);
        return m;
    }

    /**
     * 单事件干跑：body {@code {"event":"PreToolUse","subject":"Bash","input":{"command":"ls"}}}。
     * 按当前快照匹配并真实执行 hook（合成 payload，session_id=hook-test），返回合并决策。
     */
    @PostMapping("/hooks/test")
    public Map<String, Object> test(@RequestBody(required = false) Map<String, Object> body) {
        String event = body == null ? null : str(body.get("event"));
        String canonical = HookRegistry.canonicalEventForTest(event);
        if (canonical == null) {
            return fail("event 必须是 SessionStart/UserPromptSubmit/PreToolUse/PostToolUse/Stop 之一");
        }
        String subject = body == null ? null : str(body.get("subject"));
        Map<String, Object> input = body == null ? null : castMap(body.get("input"));
        String inputJson = input == null ? "{}" : com.alibaba.fastjson2.JSON.toJSONString(input);
        if (HookEvent.PRE_TOOL_USE.equals(canonical) || HookEvent.POST_TOOL_USE.equals(canonical)) {
            if (subject == null || subject.isBlank()) {
                return fail("PreToolUse/PostToolUse 需要 subject（工具名，如 executeCommand）");
            }
        }
        String payload = switch (canonical) {
            case HookEvent.SESSION_START -> HookEvent.sessionStart("hook-test", "", "startup");
            case HookEvent.USER_PROMPT_SUBMIT -> HookEvent.userPromptSubmit("hook-test", "",
                    str(body == null ? null : body.get("prompt")));
            case HookEvent.PRE_TOOL_USE -> HookEvent.preToolUse("hook-test", "", subject, inputJson, "hook-test");
            case HookEvent.POST_TOOL_USE -> HookEvent.postToolUse("hook-test", "", subject, inputJson,
                    "hook-test", str(body == null ? null : body.get("response")));
            default -> HookEvent.stop("hook-test", "");
        };
        long started = System.currentTimeMillis();
        HookProtocol.HookOutput out = runner.runAll(canonical, registry.groupsFor(canonical),
                subject, payload, "hook-test", null);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("event", canonical);
        m.put("subject", subject == null ? "" : subject);
        m.put("rank", HookProtocol.rankName(out.rank()));
        if (out.reason() != null) {
            m.put("reason", out.reason());
        }
        if (out.additionalContext() != null) {
            m.put("additionalContext", out.additionalContext());
        }
        // v3：hook 请求改写工具入参——开关开启则标 applied，否则沿用 v2.1 告警
        if (out.updatedInput() != null && !out.updatedInput().isBlank()) {
            boolean applied = hookService != null && hookService.rewriteEnabled();
            m.put(applied ? "updatedInputApplied" : "updatedInputIgnored", true);
            m.put("updatedInput", out.updatedInput());
            m.put("notice", applied ? HookService.UPDATED_INPUT_APPLIED_NOTICE : HookService.UPDATED_INPUT_NOTICE);
        }
        m.put("continueFalse", out.continueFalse());
        m.put("durationMs", System.currentTimeMillis() - started);
        return m;
    }

    private Map<String, Object> snapshot(String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("eventCount", registry.eventCount());
        m.put("hookCount", registry.hookCount());
        m.put("configPaths", java.util.List.of(
                registry.userConfigPath().toString(), registry.projectConfigPath().toString()));
        m.put("loadedAt", registry.loadedAt());
        if (registry.lastError() != null) {
            m.put("lastError", registry.lastError());
        }
        m.put("userConfig", readRaw(registry.userConfigPath()));
        m.put("projectConfig", readRaw(registry.projectConfigPath()));
        if (message != null) {
            m.put("message", message);
        }
        return m;
    }

    private static String readRaw(Path path) {
        try {
            return Files.isRegularFile(path) ? Files.readString(path) : null;
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object raw) {
        return raw instanceof Map ? (Map<String, Object>) raw : null;
    }

    private static String str(Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }

    private static Map<String, Object> fail(String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", message);
        return m;
    }
}
