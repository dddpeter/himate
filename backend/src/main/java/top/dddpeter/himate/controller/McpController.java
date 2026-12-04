package top.dddpeter.himate.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import top.dddpeter.himate.config.McpManager;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 管理端点（PLAN-V3 R3）：列出 server 与连接状态、工具清单，支持热重载。
 *
 * <p>重载后已缓存的 assistant 也会用上新工具（经 {@code DelegatingMcpToolProvider} 动态委托），
 * 因此这里不需要逐出模型缓存。
 */
@RestController
@RequestMapping("/api/v1/himate")
public class McpController {

    private static final Logger log = LoggerFactory.getLogger(McpController.class);

    private final McpManager manager;

    public McpController(McpManager manager) {
        this.manager = manager;
    }

    /** MCP 状态总览：server 列表（含工具名）、配置文件路径、加载时间。 */
    @GetMapping("/mcp")
    public Map<String, Object> list() {
        return snapshot(null);
    }

    /** 重新读取 mcp.json 并重建客户端（关闭旧客户端）。 */
    @PostMapping("/mcp/reload")
    public Map<String, Object> reload() {
        try {
            List<McpManager.ServerStatus> statuses = manager.reload();
            long connected = statuses.stream().filter(McpManager.ServerStatus::connected).count();
            Map<String, Object> m = snapshot(connected + " 个 server 已连接，重载完成");
            m.put("ok", true);
            return m;
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            log.warn("MCP 重载失败: {}", msg);
            Map<String, Object> m = snapshot(null);
            m.put("ok", false);
            m.put("error", "重载失败：" + msg);
            return m;
        }
    }

    private Map<String, Object> snapshot(String message) {
        List<Map<String, Object>> servers = new ArrayList<>();
        for (McpManager.ServerStatus s : manager.statuses()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", s.name());
            item.put("url", s.url());
            item.put("enabled", s.enabled());
            item.put("connected", s.connected());
            item.put("toolCount", s.toolCount());
            item.put("tools", s.tools());
            if (s.error() != null) {
                item.put("error", s.error());
            }
            servers.add(item);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("servers", servers);
        m.put("total", servers.size());
        m.put("connected", servers.stream().filter(x -> Boolean.TRUE.equals(x.get("connected"))).count());
        m.put("configPaths", manager.configPaths());
        m.put("loadedAt", manager.loadedAt());
        if (message != null) {
            m.put("message", message);
        }
        return m;
    }
}