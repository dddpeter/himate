package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import top.dddpeter.himate.tools.ShellModeStore;
import top.dddpeter.himate.tools.ShellProperties;
import top.dddpeter.himate.tools.ShellTools;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本地命令管理端点（PLAN-V3 R5）：状态总览、切换运行模式、确认回执、执行历史。
 *
 * <p>确认流程：模型发起命令 → 后端阻塞等待 → 本页「待确认」列表展示 → 用户放行/拒绝 →
 * 工具继续或返回「未确认」。超时（默认 120s）自动拒绝。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class ShellController {

    private static final Logger log = LoggerFactory.getLogger(ShellController.class);

    private final ShellProperties properties;
    private final ShellModeStore modeStore;
    private final ShellConfirmService confirmService;
    private final ShellHistoryStore historyStore;
    private final ShellTools shellTools;

    public ShellController(ShellProperties properties,
                           ShellModeStore modeStore,
                           ShellConfirmService confirmService,
                           ShellHistoryStore historyStore,
                           ShellTools shellTools) {
        this.properties = properties;
        this.modeStore = modeStore;
        this.confirmService = confirmService;
        this.historyStore = historyStore;
        this.shellTools = shellTools;
    }

    /** 本地命令总览：总闸、模式、工作目录、待确认列表。 */
    @GetMapping("/tools/shell")
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("allowed", properties.isAllowed());
        m.put("mode", modeStore.mode());
        m.put("modes", List.of("off", "confirm", "auto"));
        m.put("cwd", shellTools.cwd().toString());
        m.put("maxTimeoutSeconds", properties.getMaxTimeoutSeconds());
        m.put("confirmTimeoutSeconds", properties.getConfirmTimeoutSeconds());
        m.put("maxOutputBytes", properties.getMaxOutputBytes());
        m.put("pending", confirmService.pending());
        return m;
    }

    /** 切换运行模式（off/confirm/auto）。 */
    @PutMapping("/tools/shell/mode")
    public Map<String, Object> setMode(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("mode");
        if (raw == null) {
            return Map.of("ok", false, "error", "缺少 mode 参数");
        }
        if (!properties.isAllowed()) {
            return Map.of("ok", false, "error", "总闸未打开（agent.shell.allowed=false），需改配置并重启");
        }
        try {
            String mode = modeStore.setMode(String.valueOf(raw));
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
}
