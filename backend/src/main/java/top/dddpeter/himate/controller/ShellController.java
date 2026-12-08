package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.tools.ShellConfirmService;
import top.dddpeter.himate.tools.ShellHistoryStore;
import top.dddpeter.himate.tools.ShellProperties;
import top.dddpeter.himate.tools.ShellSettings;
import top.dddpeter.himate.tools.ShellTools;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本地命令管理端点（PLAN-V3 R5）：总闸开关、允许目录、运行模式、确认回执、执行历史。
 *
 * <p>总闸与允许目录都存 SQLite，改完即时生效（{@link ShellSettings} 每轮取当前值，
 * 不依赖 assistant 缓存重建）。确认流程：模型发起命令 → 后端阻塞等待 →
 * 本页「待确认」列表展示 → 用户放行/拒绝 → 工具继续或返回「未确认」，超时自动拒绝。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class ShellController {

    private static final Logger log = LoggerFactory.getLogger(ShellController.class);

    private final ShellProperties properties;
    private final ShellSettings settings;
    private final ShellConfirmService confirmService;
    private final ShellHistoryStore historyStore;
    private final ShellTools shellTools;

    private final top.dddpeter.himate.tools.HitlPolicyService hitlPolicyService;
    private final top.dddpeter.himate.tools.ShellSafeList safeList;

    public ShellController(ShellProperties properties,
                           ShellSettings settings,
                           ShellConfirmService confirmService,
                           ShellHistoryStore historyStore,
                           ShellTools shellTools,
                           top.dddpeter.himate.tools.HitlPolicyService hitlPolicyService,
                           top.dddpeter.himate.tools.ShellSafeList safeList) {
        this.properties = properties;
        this.settings = settings;
        this.confirmService = confirmService;
        this.historyStore = historyStore;
        this.shellTools = shellTools;
        this.hitlPolicyService = hitlPolicyService;
        this.safeList = safeList;
    }

    /** 会话级 HITL 档位查询（ask 默认）。 */
    @org.springframework.web.bind.annotation.GetMapping("/tools/hitl/{sessionId}")
    public Map<String, Object> hitlPolicy(@org.springframework.web.bind.annotation.PathVariable String sessionId) {
        var policy = hitlPolicyService.policyOf(sessionId);
        return Map.of("mode", policy.mode(), "tools", policy.tools());
    }

    /** 会话级 HITL 档位设置：{mode: ask|allow_all|allow_tools, tools?: [工具名...]}；mode=ask 清白名单。 */
    @org.springframework.web.bind.annotation.PutMapping("/tools/hitl/{sessionId}")
    public Map<String, Object> setHitlPolicy(
            @org.springframework.web.bind.annotation.PathVariable String sessionId,
            @org.springframework.web.bind.annotation.RequestBody Map<String, Object> body) {
        try {
            String mode = body == null ? null : String.valueOf(body.getOrDefault("mode", "ask"));
            @SuppressWarnings("unchecked")
            List<String> tools = body == null ? null : (List<String>) body.getOrDefault("tools", List.of());
            var policy = hitlPolicyService.setPolicy(sessionId, mode, tools);
            return Map.of("ok", true, "mode", policy.mode(), "tools", policy.tools());
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", e.getMessage());
        } catch (Exception e) {
            return Map.of("ok", false, "error", "策略保存失败：" + e.getMessage());
        }
    }

    /** 本地命令总览：总闸、允许目录（用户配置 + 项目目录分区）、模式、默认工作目录、待确认列表。 */
    @GetMapping("/tools/shell")
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("allowed", settings.enabled());
        m.put("mode", settings.mode());
        m.put("modes", List.of("off", "confirm", "auto"));
        m.put("cwd", settings.defaultCwd().toString());
        m.put("dirs", settings.dirs().stream().map(Path::toString).toList());
        // 项目目录：读时推导并入允许目录，这里单独列出供界面只读展示
        m.put("projectDirs", settings.effectiveDirs().stream()
                .filter(d -> !settings.dirs().contains(d))
                .map(Path::toString).toList());
        m.put("defaultDirs", defaultDirHints());
        m.put("maxTimeoutSeconds", properties.getMaxTimeoutSeconds());
        m.put("confirmTimeoutSeconds", properties.getConfirmTimeoutSeconds());
        m.put("maxOutputBytes", properties.getMaxOutputBytes());
        m.put("shell", settings.shell());
        m.put("shells", ShellSettings.SHELLS.stream().sorted().toList());
        m.put("shellResolved", shellTools.resolvedShell());
        m.put("safeCommands", safeList.extras());
        m.put("builtinSafeVerbs", safeList.builtinVerbs(shellTools.resolvedShellKind()));
        m.put("pending", confirmService.pending());
        return m;
    }

    /**
     * 安全命令白名单（confirm 模式免确认动词表）：{@code {commands: [动词...]}} 全量替换。
     * 动词仅单个词（无空格/管道/重定向），上限 64 条、单条 128 字符；返回 {@code ok=false}
     * 时携带 {@code error}。
     */
    @org.springframework.web.bind.annotation.PutMapping("/tools/shell/safe-commands")
    public Map<String, Object> setSafeCommands(
            @org.springframework.web.bind.annotation.RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("commands");
        if (!(raw instanceof List<?> list)) {
            return Map.of("ok", false, "error", "缺少 commands 参数");
        }
        try {
            List<String> saved = safeList.setExtras(list.stream().map(String::valueOf).toList());
            return Map.of("ok", true, "commands", saved);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Map.of("ok", false, "error", e.getMessage());
        }
    }

    /**
     * 切换 shell（仅 Windows 生效，其他平台恒用 sh）：auto=bash→PowerShell→cmd 探测，
     * 或关键字/自定义可执行文件路径；下一轮命令即生效，无需重启。
     */
    @PutMapping("/tools/shell/shell")
    public Map<String, Object> setShell(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("shell");
        if (raw == null || String.valueOf(raw).isBlank()) {
            return Map.of("ok", false, "error", "缺少 shell 参数（可选 auto/bash/powershell/cmd 或可执行文件路径）");
        }
        try {
            String shell = settings.setShell(String.valueOf(raw));
            log.info("shell 切换为: {}（实际使用: {}）", shell, shellTools.resolvedShell());
            return Map.of("ok", true, "shell", shell, "shellResolved", shellTools.resolvedShell(),
                    "message", "已切换为 " + shell);
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", e.getMessage());
        }
    }

    /** 开关总闸（即时生效；关闭后模型调用工具会被直接拒绝）。 */
    @PutMapping("/tools/shell/enabled")
    public Map<String, Object> setEnabled(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("enabled");
        if (raw == null) {
            return Map.of("ok", false, "error", "缺少 enabled 参数");
        }
        boolean next = Boolean.parseBoolean(String.valueOf(raw));
        if (next && "off".equals(settings.mode())) {
            // 打开总闸时若模式仍是 off，顺手切到「需确认」，避免开了却什么都执行不了
            settings.setMode("confirm");
        }
        settings.setEnabled(next);
        log.info("本地命令总闸经管理界面切换: enabled={}", next);
        return Map.of("ok", true, "enabled", next);
    }

    /** 允许目录列表（整体替换；路径支持 ~ 前缀，必须已存在）。 */
    @PutMapping("/tools/shell/dirs")
    public Map<String, Object> setDirs(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("dirs");
        if (!(raw instanceof List<?> list)) {
            return Map.of("ok", false, "error", "缺少 dirs 数组");
        }
        List<String> dirs = list.stream()
                .filter(java.util.Objects::nonNull)
                .map(String::valueOf)
                .toList();
        try {
            List<String> saved = settings.setDirs(dirs);
            return Map.of("ok", true, "dirs", saved);
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", e.getMessage());
        }
    }

    /** 清空执行历史。 */
    @DeleteMapping("/tools/shell/history")
    public Map<String, Object> clearHistory() {
        int removed = historyStore.clear();
        log.info("本地命令历史已清空: {} 条", removed);
        return Map.of("ok", true, "removed", removed);
    }

    /** 切换运行模式（off/confirm/auto），与总闸无关。 */
    @PutMapping("/tools/shell/mode")
    public Map<String, Object> setMode(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("mode");
        if (raw == null) {
            return Map.of("ok", false, "error", "缺少 mode 参数");
        }
        try {
            String mode = settings.setMode(String.valueOf(raw));
            return Map.of("ok", true, "mode", mode, "message", "已切换为 " + mode);
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", e.getMessage());
        }
    }

    /** 确认回执：放行/拒绝某条待确认命令。 */
    @PostMapping("/tools/shell/{confirmId}")
    public Map<String, Object> settle(@PathVariable String confirmId, @RequestBody Map<String, Object> body) {
        boolean approve = body != null && Boolean.parseBoolean(String.valueOf(body.get("approve")));
        boolean done = confirmService.settle(confirmId, approve);
        if (!done) {
            return Map.of("ok", false, "error", "确认项不存在或已结束");
        }
        log.info("本地命令确认回执: id={} approve={}", confirmId, approve);
        return Map.of("ok", true, "approve", approve);
    }

    /** 执行历史（倒序，默认 20 条）。 */
    @GetMapping("/tools/shell/history")
    public Map<String, Object> history(@RequestParam(defaultValue = "20") int limit) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", historyStore.recent(limit));
        return m;
    }

    /** 首次默认允许目录提示（前端展示"推荐加入"，不参与校验）。 */
    private List<String> defaultDirHints() {
        String home = System.getProperty("user.home");
        return List.of(home + "/.himate", home);
    }
}
