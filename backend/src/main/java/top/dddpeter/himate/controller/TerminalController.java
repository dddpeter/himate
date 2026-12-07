package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import top.dddpeter.himate.terminal.TerminalSettings;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 内嵌终端设置接口（PLAN-TERMINAL）：总闸状态查询与切换（拍板 Q2=默认关）。
 * 鉴权由 AuthFilter 统一强制；WS 通道自身另有首条消息鉴权，见 TerminalWebSocketHandler。
 */
@RestController
@RequestMapping("/api/v1/himate/terminal")
public class TerminalController {

    private static final Logger log = LoggerFactory.getLogger(TerminalController.class);

    private final TerminalSettings settings;

    public TerminalController(TerminalSettings settings) {
        this.settings = settings;
    }

    /** 终端设置总览：总闸状态。 */
    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("enabled", settings.enabled());
        return m;
    }

    /** 开关总闸（即时生效：关闭后新建 WS 连接在鉴权阶段被拒，已连会话不中断）。 */
    @PutMapping("/enabled")
    public Map<String, Object> setEnabled(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("enabled");
        if (raw == null) {
            return Map.of("ok", false, "error", "缺少 enabled 参数");
        }
        boolean next = Boolean.parseBoolean(String.valueOf(raw));
        settings.setEnabled(next);
        log.info("内嵌终端总闸经管理界面切换: enabled={}", next);
        return Map.of("ok", true, "enabled", next);
    }
}
