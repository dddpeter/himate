package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.runtime.AutoStartService;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 开机自启管理端点（设置 → 运行环境）：查询/切换登录自启项。
 *
 * <p>照 ShellController/WebToolsController 模式：Map 进出 + {@code ok/error}。
 * 实际注册由 {@link AutoStartService} 完成（Windows Run 键 / Linux XDG autostart /
 * macOS LaunchAgent），状态实查 OS 不落库。端点仅回环可达（LocalOnlyFilter），
 * 写入内容 = 固定模板 + 服务端推导的壳 exe 路径，不接受客户端路径。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class AutoStartController {

    private static final Logger log = LoggerFactory.getLogger(AutoStartController.class);

    private final AutoStartService autoStartService;

    public AutoStartController(AutoStartService autoStartService) {
        this.autoStartService = autoStartService;
    }

    /** 开机自启状态：supported=桌面安装版；enabled=OS 条目生效。 */
    @GetMapping("/app/autostart")
    public Map<String, Object> status() {
        AutoStartService.Status s = autoStartService.status();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("supported", s.supported());
        m.put("enabled", s.enabled());
        if (s.exePath() != null) {
            m.put("exePath", s.exePath());
        }
        m.put("os", System.getProperty("os.name", ""));
        return m;
    }

    /** 开/关开机自启（幂等；开启时按当前 exe 重写条目）。 */
    @PutMapping("/app/autostart/enabled")
    public Map<String, Object> setEnabled(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("enabled");
        if (raw == null) {
            return Map.of("ok", false, "error", "缺少 enabled 参数");
        }
        boolean next = Boolean.parseBoolean(String.valueOf(raw));
        try {
            autoStartService.setEnabled(next);
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()));
        } catch (Exception e) {
            log.warn("开机自启切换失败: enabled={} err={}", next, e.getMessage());
            return Map.of("ok", false, "error", "切换失败: " + e.getMessage());
        }
        log.info("开机自启经管理界面切换: enabled={}", next);
        AutoStartService.Status s = autoStartService.status();
        return Map.of("ok", true, "enabled", s.enabled());
    }
}
