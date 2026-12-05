package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.config.NetworkSettings;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 服务监听端点（设置 → 运行环境）：查询/切换绑定范围（仅本机 / 局域网）。
 *
 * <p>照 AutoStartController 模式：Map 进出 + {@code ok/error}。实际绑定由
 * {@link NetworkSettings} 在容器创建期套用（db 优先于 env/yml），运行中改绑定
 * 地址做不到，保存后提示重启。端点仅回环可达（LocalOnlyFilter）；切到局域网
 * 模式后本端点对外部来源也放开——无鉴权版本只应出现在可信网络。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class NetworkController {

    private static final Logger log = LoggerFactory.getLogger(NetworkController.class);

    private final NetworkSettings networkSettings;
    private final Environment env;

    public NetworkController(NetworkSettings networkSettings, Environment env) {
        this.networkSettings = networkSettings;
        this.env = env;
    }

    /** 监听状态：期望模式 / 本进程生效模式 / 端口 / 是否需重启。 */
    @GetMapping("/app/network")
    public Map<String, Object> status() {
        String desired = networkSettings.desiredMode();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("mode", desired);
        m.put("address", NetworkSettings.addressText(desired));
        m.put("source", networkSettings.dbMode() != null ? "db" : "default");
        m.put("activeMode", networkSettings.activeMode());
        m.put("activeAddress", NetworkSettings.addressText(networkSettings.activeMode()));
        m.put("restartRequired", networkSettings.restartRequired());
        m.put("port", actualPort());
        return m;
    }

    /** 切换监听范围（local / lan）；绑定地址重启后生效，回环过滤随保存即时切换。 */
    @PutMapping("/app/network/mode")
    public Map<String, Object> setMode(@RequestBody Map<String, Object> body) {
        Object raw = body == null ? null : body.get("mode");
        if (raw == null) {
            return Map.of("ok", false, "error", "缺少 mode 参数");
        }
        String next;
        try {
            next = networkSettings.save(String.valueOf(raw));
        } catch (IllegalArgumentException e) {
            return Map.of("ok", false, "error", String.valueOf(e.getMessage()));
        } catch (RuntimeException e) {
            log.warn("服务监听模式保存失败: mode={} err={}", raw, e.getMessage());
            return Map.of("ok", false, "error", "保存失败: " + e.getMessage());
        }
        log.info("服务监听模式经管理界面切换: mode={}", next);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("mode", next);
        m.put("address", NetworkSettings.addressText(next));
        m.put("restartRequired", networkSettings.restartRequired());
        m.put("message", NetworkSettings.MODE_LAN.equals(next)
                ? "已允许局域网访问；重启 HiMate 后生效"
                : "已设为仅本机；重启 HiMate 后收回端口");
        return m;
    }

    /** 实际监听端口（与 RuntimeInfoService 同口径：容器就绪值优先，未就绪退回配置值）。 */
    private String actualPort() {
        String local = env.getProperty("local.server.port");
        if (local != null && !local.isBlank()) {
            return local;
        }
        return env.getProperty("server.port", "8080");
    }
}
