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
 * 本地命令管理端点（PLAN-V3 R5）：总闸开关、允许目录、运行模式、敏感写入确认回执、执行历史。
 *
 * <p>总闸与允许目录都存 SQLite，改完即时生效（{@link ShellSettings} 每轮取当前值，
 * 不依赖 assistant 缓存重建）。确认回执端点服务危险命令（黑名单命中，{@code ShellTools}
 * 登记）与敏感文件写入（{@code FileTools} 登记）两类确认项。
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

    public ShellController(ShellProperties properties,
                           ShellSettings settings,
                           ShellConfirmService confirmService,
                           ShellHistoryStore historyStore,
                           ShellTools shellTools) {
        this.properties = properties;
        this.settings = settings;
        this.confirmService = confirmService;
        this.historyStore = historyStore;
        this.shellTools = shellTools;
    }

    /** 本地命令总览：总闸、允许目录（用户配置 + 项目目录分区）、模式、默认工作目录、待确认列表。 */
    @GetMapping("/tools/shell")
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("allowed", settings.enabled());
        m.put("mode", settings.mode());
        m.put("modes", List.of("off", "auto"));
        m.put("cwd", settings.defaultCwd().toString());
        m.put("dirs", settings.dirs().stream().map(Path::toString).toList());
        // 项目目录：读时推导并入允许目录，这里单独列出供界面只读展示
        m.put("projectDirs", settings.effectiveDirs().stream()
                .filter(d -> !settings.dirs().contains(d))
                .map(Path::toString).toList());
        m.put("defaultDirs", defaultDirHints());
        m.put("maxTimeoutSeconds", shellTools.effectiveMaxTimeoutSeconds());
        m.put("confirmTimeoutSeconds", properties.getConfirmTimeoutSeconds());
        m.put("maxOutputBytes", properties.getMaxOutputBytes());
        m.put("shell", settings.shell());
        m.put("shells", ShellSettings.SHELLS.stream().sorted().toList());
        m.put("shellResolved", shellTools.resolvedShell());
        m.put("pending", confirmService.pending());
        return m;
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
            // 打开总闸时若模式仍是 off，顺手切到 auto，避免开了却什么都执行不了
            settings.setMode("auto");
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

    /** 切换运行模式（off/auto），与总闸无关。 */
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

    /**
     * 修改单次执行上限秒数（运行时可配，下一轮命令即生效）。
     *
     * <p>为什么要暴露：长任务（全量构建/全量测试）常超 120s，而外层工具预算会跟着本值走，
     * 避免「外层先掐断、内层还在跑」的孤儿进程。改动落库（{@code tools.shell.max-timeout-seconds}）。
     */
    @PutMapping("/tools/shell/max-timeout-seconds")
    public Map<String, Object> setMaxTimeoutSeconds(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("maxTimeoutSeconds");
        if (raw == null) {
            return Map.of("ok", false, "error", "缺少 maxTimeoutSeconds 参数");
        }
        int next;
        try {
            next = Integer.parseInt(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            return Map.of("ok", false, "error", "maxTimeoutSeconds 必须是整数秒");
        }
        try {
            int saved = settings.setMaxTimeoutSeconds(next);
            return Map.of("ok", true, "maxTimeoutSeconds", saved,
                    "message", "单次执行上限已设为 " + saved + "s");
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", e.getMessage());
        }
    }

    /** 确认回执：放行/拒绝敏感文件写入等待确认项（FileTools 登记）。
     *  body.allowRound=true 且 approve=true 时额外发放「本轮全部放行」通行证：
     *  该会话本回合后续确认不再弹卡，已挂起的待确认项一并放行。 */
    @PostMapping("/tools/shell/{confirmId}")
    public Map<String, Object> settle(@PathVariable String confirmId, @RequestBody Map<String, Object> body) {
        boolean approve = body != null && Boolean.parseBoolean(String.valueOf(body.get("approve")));
        boolean allowRound = body != null && Boolean.parseBoolean(String.valueOf(body.get("allowRound")));
        boolean done = approve && allowRound
                ? confirmService.settleWithRound(confirmId)
                : confirmService.settle(confirmId, approve);
        if (!done) {
            return Map.of("ok", false, "error", "确认项不存在或已结束");
        }
        log.info("确认回执: id={} approve={} allowRound={}", confirmId, approve, allowRound);
        return Map.of("ok", true, "approve", approve, "allowRound", allowRound);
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
